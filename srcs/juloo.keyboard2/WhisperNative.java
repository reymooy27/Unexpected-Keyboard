package juloo.keyboard2;

import java.util.concurrent.atomic.AtomicBoolean;

final class WhisperNative
{
  static final boolean LOADED;
  static
  {
    boolean ok = false;
    try
    {
      System.loadLibrary("local_whisper");
      ok = true;
    }
    catch (Throwable _t) {}
    LOADED = ok;
  }

  static boolean available() { return LOADED; }

  static native String transcribeNative(String model, String pcm,
      long offset_samples, int count_samples, String language, int threads,
      AtomicBoolean cancelled);

  static native void warmupNative(String model);

  private WhisperNative() {}
}
