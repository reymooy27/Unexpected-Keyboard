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
      System.loadLibrary("tinyasr_jni");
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

  // Live recognition: audio in, the text so far out; Stop returns the final text and frees the session.
  static native boolean sessionStartNative(String model, String language, int threads);
  static native String sessionPushNative(byte[] pcm, int len);
  static native String sessionStopNative();

  private WhisperNative() {}
}
