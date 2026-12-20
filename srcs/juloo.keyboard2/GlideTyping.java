package juloo.keyboard2;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Track a glide path over the letter keys and decode it to dictionary words.

    This decoder keeps the raw pointer path and the letters that were crossed,
    keeps words whose letters are a subsequence of the crossed keys, then ranks
    them by shape distance to the word's ideal path and frequency. */
public final class GlideTyping
{
  public static final class Word
  {
    public final String text;
    public final int freq;

    public Word(String text, int freq)
    {
      this.text = text;
      this.freq = freq;
    }
  }

  private static final int MAX_PATH_POINTS = 32;
  private static final String[] NO_WORDS = new String[0];

  private final ArrayList<float[]> _points = new ArrayList<float[]>();
  private final ArrayList<String> _letters = new ArrayList<String>();
  private boolean _active = false;

  public GlideTyping(float x, float y, String letter)
  {
    add_point(x, y);
    add_letter(letter);
  }

  public void activate() { _active = true; }
  public boolean active() { return _active; }
  public List<float[]> points() { return _points; }
  public int letter_count() { return _letters.size(); }

  public void add_point(float x, float y)
  {
    if (!_points.isEmpty())
    {
      float[] last = _points.get(_points.size() - 1);
      float dx = x - last[0];
      float dy = y - last[1];
      if (dx * dx + dy * dy < 4.f) // Ignore sub-pixel jitter.
        return;
    }
    _points.add(new float[] { x, y });
  }

  /** Add a letter key crossed by the pointer. Consecutive duplicates are
      ignored. */
  public void add_letter(String letter)
  {
    if (letter == null || letter.length() != 1)
      return;
    String l = letter.toLowerCase(Locale.ROOT);
    if (!_letters.isEmpty() && _letters.get(_letters.size() - 1).equals(l))
      return;
    _letters.add(l);
  }

  /** Return the lowercase letter of a key value, or [null] if it isn't a
      single letter. */
  public static String letter_of(KeyValue kv)
  {
    if (kv == null)
      return null;
    String s;
    switch (kv.getKind())
    {
      case Char: s = String.valueOf(kv.getChar()); break;
      case String: s = kv.getString(); break;
      default: return null;
    }
    if (s.length() != 1 || !Character.isLetter(s.charAt(0)))
      return null;
    return String.valueOf(Character.toLowerCase(s.charAt(0)));
  }

  public String[] decode(List<Word> words, Map<String, float[]> centers,
      float keyWidth, int max)
  {
    if (max <= 0 || _points.size() < 2 || _letters.size() < 2)
      return NO_WORDS;
    float[][] path = resample(_points, MAX_PATH_POINTS);
    if (path.length < 2)
      return NO_WORDS;
    String pathLetters = collapse(join(_letters));
    if (pathLetters.length() < 2)
      return NO_WORDS;

    String[] best = new String[max];
    float[] scores = new float[max];
    int count = 0;
    float fw = Math.max(keyWidth, 1.f);

    for (Word w : words)
    {
      String text = w.text.toLowerCase(Locale.ROOT);
      String folded = collapse(text);
      if (folded.length() < 2 || folded.length() > pathLetters.length() + 2)
        continue;
      if (!subsequence(folded, pathLetters))
        continue;
      float[][] wc = word_centers(folded, centers);
      if (wc == null)
        continue;
      float[][] ideal = resample(Arrays.asList(wc), path.length);
      if (ideal.length < 2)
        continue;
      float score = score(path, ideal, fw, w.freq);
      if (count < max || score < scores[count - 1])
      {
        int i = (count < max) ? count++ : max - 1;
        while (i > 0 && score < scores[i - 1])
        {
          scores[i] = scores[i - 1];
          best[i] = best[i - 1];
          i--;
        }
        scores[i] = score;
        best[i] = text;
      }
    }

    if (count == max)
      return best;
    String[] out = new String[count];
    System.arraycopy(best, 0, out, 0, count);
    return out;
  }

  static String join(List<String> letters)
  {
    StringBuilder b = new StringBuilder();
    for (String l : letters)
      b.append(l);
    return b.toString();
  }

  static String collapse(String s)
  {
    StringBuilder b = new StringBuilder(s.length());
    char last = 0;
    for (int i = 0; i < s.length(); i++)
    {
      char c = s.charAt(i);
      if (c != last)
        b.append(c);
      last = c;
    }
    return b.toString();
  }

  static boolean subsequence(String sub, String seq)
  {
    int j = 0;
    for (int i = 0; i < seq.length() && j < sub.length(); i++)
      if (seq.charAt(i) == sub.charAt(j))
        j++;
    return j == sub.length();
  }

  static float[][] word_centers(String word, Map<String, float[]> centers)
  {
    float[][] r = new float[word.length()][];
    for (int i = 0; i < word.length(); i++)
    {
      float[] c = centers.get(String.valueOf(word.charAt(i)));
      if (c == null)
        return null;
      r[i] = c;
    }
    return r;
  }

  /** Mean distance between the path and the word's ideal path. Both paths
      are resampled by arc length to the same number of points before this is
      called. */
  static float score(float[][] path, float[][] ideal, float keyWidth, int freq)
  {
    int n = path.length;
    float sum = 0.f;
    for (int i = 0; i < n; i++)
    {
      float dx = path[i][0] - ideal[i][0];
      float dy = path[i][1] - ideal[i][1];
      sum += dx * dx + dy * dy;
    }
    float shape = (float)Math.sqrt(sum / n);
    float start = dist(path[0], ideal[0]);
    float end = dist(path[n - 1], ideal[n - 1]);
    return shape + 0.6f * (start + end) - 0.03f * keyWidth * freq;
  }

  static float dist(float[] a, float[] b)
  {
    float dx = a[0] - b[0];
    float dy = a[1] - b[1];
    return (float)Math.sqrt(dx * dx + dy * dy);
  }

  /** Resample a polyline to [max] points, evenly by arc length. */
  static float[][] resample(List<float[]> pts, int max)
  {
    int n = pts.size();
    if (n == 0)
      return new float[0][];
    if (n == 1)
      return new float[][] { pts.get(0) };
    float[] cum = new float[n];
    for (int i = 1; i < n; i++)
      cum[i] = cum[i - 1] + dist(pts.get(i - 1), pts.get(i));
    float total = cum[n - 1];
    if (total <= 0.f)
      return new float[][] { pts.get(0) };
    float[][] out = new float[max][];
    int j = 1;
    for (int i = 0; i < max; i++)
    {
      float target = total * i / (max - 1);
      while (j < n - 1 && cum[j] < target)
        j++;
      float seg = cum[j] - cum[j - 1];
      float t = (seg <= 0.f) ? 0.f : (target - cum[j - 1]) / seg;
      float[] a = pts.get(j - 1);
      float[] b = pts.get(j);
      out[i] = new float[] { a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t };
    }
    return out;
  }
}