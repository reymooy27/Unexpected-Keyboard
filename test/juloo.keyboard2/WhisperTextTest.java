package juloo.keyboard2;

import org.junit.Test;
import static org.junit.Assert.*;

public class WhisperTextTest
{
  @Test
  public void collapsesRepeatedSentence()
  {
    assertEquals("5 detik saja.",
        WhisperService.dedupe_repetition(
          "5 detik saja. 5 detik saja. 5 detik saja."));
  }

  @Test
  public void keepsNormalText()
  {
    String s = "Halo apa kabar hari ini";
    assertEquals(s, WhisperService.dedupe_repetition(s));
  }
}
