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
  public void short_path_has_no_candidates()
  {
    String[] r = path("h").decode(words(), centers(), 10, 3);
    assertEquals(0, r.length);
  }
}