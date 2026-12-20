package juloo.keyboard2;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class GlideTypingTest
{
  public GlideTypingTest() {}

  static Map<String, float[]> centers()
  {
    Map<String, float[]> c = new HashMap<String, float[]>();
    c.put("h", new float[] { 0, 10 });
    c.put("e", new float[] { 10, 10 });
    c.put("l", new float[] { 20, 10 });
    c.put("o", new float[] { 30, 10 });
    return c;
  }

  static Map<String, float[]> qwerty()
  {
    Map<String, float[]> c = new HashMap<String, float[]>();
    String[] rows = { "qwertyuiop", "asdfghjkl", "zxcvbnm" };
    float[] shifts = { 0.f, 0.5f, 1.5f };
    for (int r = 0; r < rows.length; r++)
      for (int i = 0; i < rows[r].length(); i++)
        c.put(String.valueOf(rows[r].charAt(i)),
            new float[] { (shifts[r] + i + 0.5f) * 100.f,
              (r + 0.5f) * 150.f });
    return c;
  }

  static List<GlideTyping.Word> words()
  {
    return Arrays.asList(
        new GlideTyping.Word("hello", 10),
        new GlideTyping.Word("hell", 5),
        new GlideTyping.Word("help", 5),
        new GlideTyping.Word("world", 15));
  }

  static GlideTyping path(String... letters)
  {
    GlideTyping g = new GlideTyping(0, 10, letters[0]);
    for (int i = 1; i < letters.length; i++)
    {
      g.add_point(i * 10, 10);
      g.add_letter(letters[i]);
    }
    return g;
  }

  @Test
  public void decodes_simple_path()
  {
    String[] r = path("h", "e", "l", "o").decode(words(), centers(), 10, 3);
    assertEquals("hello", r[0]);
  }

  @Test
  public void ignores_extra_letters()
  {
    GlideTyping g = path("x", "h", "e", "l", "o");
    String[] r = g.decode(words(), centers(), 10, 3);
    assertEquals("hello", r[0]);
  }

  @Test
  public void prefers_matching_shape_over_extra_path_letters()
  {
    Map<String, float[]> c = qwerty();
    List<GlideTyping.Word> words = Arrays.asList(
        new GlideTyping.Word("mengapa", 14),
        new GlideTyping.Word("menggoda", 13));
    String[] letters = { "m", "e", "n", "g", "a", "p", "a" };
    float[] start = c.get(letters[0]);
    GlideTyping g = new GlideTyping(start[0], start[1], letters[0]);
    for (int i = 1; i < letters.length; i++)
    {
      float[] from = c.get(letters[i - 1]);
      float[] to = c.get(letters[i]);
      for (int s = 1; s <= 8; s++)
        g.add_point(from[0] + (to[0] - from[0]) * s / 8.f,
            from[1] + (to[1] - from[1]) * s / 8.f);
      g.add_letter(letters[i]);
      if (i == 5)
      {
        g.add_letter("o");
        g.add_letter("d");
      }
    }
    String[] r = g.decode(words, c, 100.f, 3);
    assertEquals("mengapa", r[0]);
  }

  @Test
  public void short_path_has_no_candidates()
  {
    String[] r = path("h").decode(words(), centers(), 10, 3);
    assertEquals(0, r.length);
  }
}