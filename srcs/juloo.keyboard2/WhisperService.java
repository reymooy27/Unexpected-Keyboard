package juloo.keyboard2;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build.VERSION;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public final class WhisperService extends Service
{
  static final String ACTION_START = "juloo.keyboard2.action.WHISPER_START";
  static final String ACTION_STOP = "juloo.keyboard2.action.WHISPER_STOP";
  // tinyasr model (int4 zipformer) plus its Silero VAD, both extracted next to each other in filesDir.
  static final String MODEL_ASSET = "id-ms.tzf";
  static final long MODEL_SIZE = 37020915L;
  static final String VAD_ASSET = "silero_vad.onnx";
  static final long VAD_SIZE = 2204103L;
  private static final String[] LEGACY_ASSETS = {
    "ggml-large-v3-turbo-q5_0.bin", "ggml-small-id-q8_0.bin" };
  private static final Object MODEL_LOCK = new Object();
  private static volatile boolean _preload_started = false;
  static final String LANGUAGE = "id";
  private static final int SAMPLE_RATE = 16000;
  private static final int THREADS = Math.max(1,
      Math.min(8, Runtime.getRuntime().availableProcessors()));
  private static final int NOTIF_ID = 1;
  private static final int COPIED_ID = 2;
  private static final String CHANNEL_ID = "whisper_dictation";
  private static final int WAVE_BARS = 24;

  interface Listener
  {
    void whisper_status(int res_id, boolean auto_hide);
    void whisper_partial(String text);
    void whisper_elapsed(long seconds);
    void whisper_level(float level);
    void whisper_result(String text);
  }

  static volatile WhisperService instance = null;
  static volatile Listener listener = null;
  static volatile boolean keyboard_visible = false;
  static volatile boolean recording = false;
  static volatile boolean busy = false;

  private volatile boolean _recording = false;
  private volatile boolean _busy = false;
  private volatile boolean _stop_requested = false;
  private volatile AudioRecord _audio = null;
  private final AtomicBoolean _cancel = new AtomicBoolean(false);
  private String _live_text;
  private final float[] _wave_levels = new float[WAVE_BARS];
  private int _wave_pos = 0;
  private float _wave_phase = 0f;
  private long _last_wave_ms = 0;
  private final Handler _timer_handler = new Handler(Looper.getMainLooper());
  private volatile long _timer_start_ms = 0;
  private volatile boolean _timer_active = false;
  private volatile int _foreground_title_res = R.string.notification_whisper_transcribing;

  private final Runnable _timer_tick = new Runnable() {
    public void run()
    {
      if (!_timer_active)
        return;
      post_elapsed(elapsed_seconds());
      if (!_recording)
        refresh_progress_notification();
      _timer_handler.postDelayed(this, 500);
    }
  };

  @Override
  public void onCreate()
  {
    super.onCreate();
    instance = this;
  }

  @Override
  public void onDestroy()
  {
    stop_timer();
    WhisperLog.w(this, "service onDestroy recording=" + _recording + " busy=" + _busy);
    instance = null;
    busy = false;
    recording = false;
    _cancel.set(true);
    _stop_requested = true;
    _recording = false;
    AudioRecord ar = _audio;
    if (ar != null)
    {
      try { ar.stop(); } catch (Throwable _t) {}
    }
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent _intent)
  {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int _flags, int _startId)
  {
    String action = intent != null ? intent.getAction() : null;
    WhisperLog.w(this, "onStartCommand action=" + action
        + " recording=" + _recording + " busy=" + _busy);
    if (ACTION_START.equals(action))
      start_dictation();
    else if (ACTION_STOP.equals(action))
    {
      if (_busy)
        stop_recording();
      else
        stopSelf();
    }
    return START_NOT_STICKY;
  }

  static void set_keyboard_visible(boolean visible)
  {
    keyboard_visible = visible;
    WhisperService s = instance;
    if (s != null)
      s.refresh_recording_notification();
  }

  static int current_status()
  {
    return recording ? R.string.status_whisper_recording
      : busy ? R.string.status_whisper_transcribing : 0;
  }

  static long current_elapsed_seconds()
  {
    WhisperService s = instance;
    if (s == null || !s._timer_active)
      return -1;
    return s.elapsed_seconds();
  }

  static String format_elapsed(long seconds)
  {
    long s = Math.max(0, seconds);
    return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
  }

  static void copy_and_notify(Context ctx, String text)
  {
    try
    {
      ClipboardManager cm =
        (ClipboardManager)ctx.getSystemService(Context.CLIPBOARD_SERVICE);
      if (cm != null)
        cm.setPrimaryClip(ClipData.newPlainText("Whisper dictation", text));
      NotificationManager nm =
        (NotificationManager)ctx.getSystemService(Context.NOTIFICATION_SERVICE);
      if (VERSION.SDK_INT >= 26)
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
              "Whisper dictation", NotificationManager.IMPORTANCE_LOW));
      Notification.Builder b = VERSION.SDK_INT >= 26
        ? new Notification.Builder(ctx, CHANNEL_ID)
        : new Notification.Builder(ctx);
      b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle(ctx.getString(R.string.toast_whisper_copied))
        .setContentText(text)
        .setAutoCancel(true);
      if (VERSION.SDK_INT >= 26)
        b.setTimeoutAfter(6000);
      nm.notify(COPIED_ID, b.build());
    }
    catch (Throwable _t) {}
  }

  private void start_dictation()
  {
    if (_busy)
      return;
    WhisperLog.w(this, "starting dictation visible=" + keyboard_visible);
    _cancel.set(false);
    _stop_requested = false;
    _recording = true;
    _busy = true;
    recording = true;
    busy = true;
    if (!start_foreground())
    {
      WhisperLog.w(this, "startForeground failed");
      reset_state();
      post_status(R.string.status_whisper_error, true);
      stopSelf();
      return;
    }
    start_timer();
    post_status(R.string.status_whisper_recording, false);
    new Thread(this::run, "whisper-dictation").start();
  }

  private void stop_recording()
  {
    boolean was_recording = _recording;
    WhisperLog.w(this, "stop_recording was_recording=" + was_recording);
    _recording = false;
    recording = false;
    _stop_requested = true;
    AudioRecord ar = _audio;
    if (ar != null)
    {
      try { ar.stop(); } catch (Throwable _t) {}
    }
    if (was_recording)
    {
      _timer_start_ms = SystemClock.elapsedRealtime();
      post_status(R.string.status_whisper_transcribing, false);
      update_foreground(R.string.notification_whisper_transcribing);
    }
  }

  private void reset_state()
  {
    stop_timer();
    recording = false;
    busy = false;
  }

  private boolean is_timed_status(int res_id)
  {
    return res_id == R.string.status_whisper_recording
      || res_id == R.string.status_whisper_preparing
      || res_id == R.string.status_whisper_transcribing;
  }

  private void start_timer()
  {
    _timer_start_ms = SystemClock.elapsedRealtime();
    _timer_active = true;
    _timer_handler.removeCallbacks(_timer_tick);
    _timer_handler.postDelayed(_timer_tick, 500);
  }

  private void stop_timer()
  {
    _timer_active = false;
    _timer_handler.removeCallbacks(_timer_tick);
  }

  private long elapsed_seconds()
  {
    if (!_timer_active)
      return 0;
    return Math.max(0,
        (SystemClock.elapsedRealtime() - _timer_start_ms) / 1000);
  }

  private void post_status(int res_id, boolean auto_hide)
  {
    if (!is_timed_status(res_id))
      stop_timer();
    Listener l = listener;
    if (l != null && keyboard_visible)
    {
      l.whisper_status(res_id, auto_hide);
      if (is_timed_status(res_id))
        l.whisper_elapsed(elapsed_seconds());
    }
  }

  private void post_elapsed(long seconds)
  {
    Listener l = listener;
    if (l != null && keyboard_visible)
      l.whisper_elapsed(seconds);
  }

  private void post_partial(String text)
  {
    Listener l = listener;
    if (l != null && keyboard_visible)
      l.whisper_partial(text);
  }

  private void post_level(float level)
  {
    Listener l = listener;
    if (l != null && keyboard_visible)
      l.whisper_level(level);
  }

  private void run()
  {
    WhisperLog.w(this, "worker start");
    File pcm = new File(getCacheDir(), "whisper_rec.pcm");
    AudioRecord ar = null;
    boolean live = false;
    _live_text = null;
    try
    {
      File dest = new File(getFilesDir(), MODEL_ASSET);
      if (dest.length() != MODEL_SIZE
          || new File(getFilesDir(), VAD_ASSET).length() != VAD_SIZE)
      {
        post_status(R.string.status_whisper_preparing, false);
        update_foreground(R.string.notification_whisper_transcribing);
      }
      ensure_asset(this, VAD_ASSET, VAD_SIZE);
      File model = ensure_asset(this, MODEL_ASSET, MODEL_SIZE);
      live = WhisperNative.sessionStartNative(model.getAbsolutePath(), LANGUAGE, THREADS);
      WhisperLog.w(this, "live=" + live);
      int min_buf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
          SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT, Math.max(6400, min_buf * 2));
      if (ar.getState() != AudioRecord.STATE_INITIALIZED)
        throw new IOException("Microphone unavailable");
      _audio = ar;
      ar.startRecording();
      WhisperLog.w(this, "recording started");
      byte[] buf = new byte[3200];
      try (FileOutputStream out = new FileOutputStream(pcm))
      {
        while (!_stop_requested)
        {
          int n;
          try { n = ar.read(buf, 0, buf.length); }
          catch (IllegalStateException _e) { break; }
          if (n < 0)
            break;
          if (n > 0)
          {
            int even = n - (n % 2);
            out.write(buf, 0, even);
            float sum = 0f;
            for (int i = 0; i < even; i += 2)
            {
              short s = (short)((buf[i] & 0xff) | (buf[i + 1] << 8));
              float f = s / 32768f;
              sum += f * f;
            }
            float rms = (float)Math.sqrt(sum / (even / 2));
            float level = Math.min(1f, rms * 5f);
            post_level(level);
            maybe_update_wave(level);
            if (live)
            {
              String so_far = WhisperNative.sessionPushNative(buf, even);
              if (so_far != null && !so_far.isEmpty() && !so_far.equals(_live_text))
              {
                _live_text = so_far;
                post_partial(so_far);
              }
            }
          }
        }
      }
      _recording = false;
      recording = false;
      WhisperLog.w(this, "record loop ended cancel=" + _cancel.get()
          + " bytes=" + pcm.length());
      if (_cancel.get())
      {
        WhisperNative.sessionStopNative();
        return;
      }
      long samples = pcm.length() / 2;
      if (samples <= 0)
      {
        WhisperNative.sessionStopNative();
        post_status(R.string.status_whisper_empty, true);
        return;
      }
      post_status(R.string.status_whisper_transcribing, false);
      update_foreground(R.string.notification_whisper_transcribing);
      WhisperLog.w(this, "transcribe start samples=" + samples + " live=" + live);
      long t0 = System.currentTimeMillis();
      // Live: only the last open sentence is left to decode; otherwise the whole recording, from the file.
      String text = live ? WhisperNative.sessionStopNative()
          : WhisperNative.transcribeNative(model.getAbsolutePath(),
              pcm.getAbsolutePath(), 0, (int)Math.min(samples, Integer.MAX_VALUE),
              LANGUAGE, THREADS, _cancel);
      WhisperLog.w(this, "transcribe end ms=" + (System.currentTimeMillis() - t0)
          + " len=" + (text != null ? text.length() : -1));
      if (text != null)
        text = dedupe_repetition(text.trim());
      if (text == null || text.isEmpty())
      {
        if (!_cancel.get())
          post_status(R.string.status_whisper_empty, true);
        return;
      }
      post_status(R.string.status_whisper_done, true);
      Listener l = listener;
      WhisperLog.w(this, "deliver visible=" + keyboard_visible + " listener=" + (l != null));
      if (keyboard_visible && l != null)
        l.whisper_result(text);
      else
        copy_and_notify(this, text);
    }
    catch (Throwable t)
    {
      if (live)
        WhisperNative.sessionStopNative();
      WhisperLog.w(this, "worker error " + t);
      if (!_cancel.get())
        post_status(R.string.status_whisper_error, true);
    }
    finally
    {
      WhisperLog.w(this, "worker finish");
      if (ar != null)
      {
        try
        {
          if (ar.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING)
            ar.stop();
        }
        catch (Throwable _t) {}
        try { ar.release(); } catch (Throwable _t) {}
      }
      _audio = null;
      _recording = false;
      _stop_requested = false;
      reset_state();
      pcm.delete();
      stop_foreground();
      stopSelf();
    }
  }

  private static File ensure_asset(Context ctx, String name, long size) throws IOException
  {
    synchronized (MODEL_LOCK)
    {
      for (String legacy_name : LEGACY_ASSETS)
      {
        File legacy = new File(ctx.getFilesDir(), legacy_name);
        if (legacy.exists())
          legacy.delete();
      }
      File dest = new File(ctx.getFilesDir(), name);
      if (dest.length() == size)
        return dest;
      File tmp = new File(ctx.getFilesDir(), name + ".tmp");
      InputStream in = ctx.getAssets().open(name);
      try
      {
        FileOutputStream out = new FileOutputStream(tmp);
        try
        {
          byte[] buf = new byte[1 << 16];
          int n;
          while ((n = in.read(buf)) > 0)
            out.write(buf, 0, n);
          out.getFD().sync();
        }
        finally { out.close(); }
      }
      finally { in.close(); }
      if (tmp.length() != size)
      {
        tmp.delete();
        throw new IOException("Model size mismatch");
      }
      if (dest.exists())
        dest.delete();
      if (!tmp.renameTo(dest))
      {
        tmp.delete();
        throw new IOException("Could not install model");
      }
      return dest;
    }
  }

  static void preload(Context ctx)
  {
    if (_preload_started || !WhisperNative.available())
      return;
    _preload_started = true;
    final Context app = ctx.getApplicationContext();
    new Thread(() -> {
      try
      {
        ensure_asset(app, VAD_ASSET, VAD_SIZE);
        File model = ensure_asset(app, MODEL_ASSET, MODEL_SIZE);
        WhisperLog.w(app, "preload start");
        WhisperNative.warmupNative(model.getAbsolutePath());
        WhisperLog.w(app, "preload done");
      }
      catch (Throwable t)
      {
        _preload_started = false;
        WhisperLog.w(app, "preload error " + t);
      }
    }, "whisper-preload").start();
  }

  static String dedupe_repetition(String text)
  {
    if (text == null)
      return null;
    String trimmed = text.trim();
    if (trimmed.isEmpty())
      return trimmed;
    String[] words = trimmed.split("\\s+");
    if (words.length < 2)
      return trimmed;
    String[] norm = new String[words.length];
    for (int w = 0; w < words.length; w++)
      norm[w] = norm_word(words[w]);
    ArrayList<String> out = new ArrayList<>();
    int i = 0;
    while (i < words.length)
    {
      int best = 0;
      int max = Math.min(62, (words.length - i) / 2);
      for (int p = max; p >= 2; p--)
      {
        boolean eq = true;
        for (int k = 0; k < p; k++)
          if (!norm[i + k].equals(norm[i + p + k]))
          {
            eq = false;
            break;
          }
        if (eq)
        {
          best = p;
          break;
        }
      }
      if (best > 0)
      {
        for (int k = 0; k < best; k++)
          out.add(words[i + k]);
        int next = i + 2 * best;
        while (next + best <= words.length)
        {
          boolean eq = true;
          for (int k = 0; k < best; k++)
            if (!norm[next + k].equals(norm[i + k]))
            {
              eq = false;
              break;
            }
          if (!eq)
            break;
          next += best;
        }
        i = next;
      }
      else
      {
        out.add(words[i]);
        i++;
      }
    }
    return String.join(" ", out);
  }

  private static String norm_word(String w)
  {
    StringBuilder sb = new StringBuilder(w.length());
    for (int i = 0; i < w.length(); i++)
    {
      char c = Character.toLowerCase(w.charAt(i));
      if (Character.isLetterOrDigit(c))
        sb.append(c);
    }
    return sb.toString();
  }

  private Notification.Builder base_builder()
  {
    NotificationManager nm =
      (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
    if (VERSION.SDK_INT >= 26)
      nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
            "Whisper dictation", NotificationManager.IMPORTANCE_LOW));
    Notification.Builder b = VERSION.SDK_INT >= 26
      ? new Notification.Builder(this, CHANNEL_ID)
      : new Notification.Builder(this);
    return b.setSmallIcon(android.R.drawable.ic_btn_speak_now);
  }

  private PendingIntent stop_intent()
  {
    Intent i = new Intent(this, WhisperService.class).setAction(ACTION_STOP);
    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
    if (VERSION.SDK_INT >= 23)
      flags |= PendingIntent.FLAG_IMMUTABLE;
    return PendingIntent.getService(this, 0, i, flags);
  }

  private Notification recording_notification()
  {
    int title = keyboard_visible
      ? R.string.notification_whisper_recording
      : R.string.notification_whisper_background;
    int text = keyboard_visible
      ? R.string.notification_whisper_recording_text
      : R.string.notification_whisper_background_text;
    Notification.Builder b = base_builder()
      .setOngoing(true)
      .setContentTitle(getString(title))
      .setContentText(getString(text) + " " + format_elapsed(elapsed_seconds()))
      .addAction(android.R.drawable.ic_media_pause,
          getString(R.string.status_whisper_stop), stop_intent());
    if (VERSION.SDK_INT >= 24)
    {
      RemoteViews v = content_view(title, text, true);
      b.setCustomContentView(v);
      b.setCustomBigContentView(v);
    }
    return b.build();
  }

  private Notification progress_notification(int title_res)
  {
    int text_res = R.string.notification_whisper_transcribing_text;
    String title = getString(title_res);
    Notification.Builder b = base_builder()
      .setOngoing(true)
      .setContentTitle(title)
      .setContentText(title + " " + format_elapsed(elapsed_seconds()));
    if (VERSION.SDK_INT >= 24)
    {
      RemoteViews v = content_view(title_res, text_res, false);
      b.setCustomContentView(v);
      b.setCustomBigContentView(v);
    }
    return b.build();
  }

  private boolean night_mode()
  {
    return (getResources().getConfiguration().uiMode
        & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
  }

  private RemoteViews content_view(int title_res, int text_res,
      boolean show_wave)
  {
    boolean night = night_mode();
    int main_color = night ? 0xFFFFFFFF : 0xFF000000;
    int sub_color = night ? 0xFFB3B3B3 : 0xFF555555;
    RemoteViews v = new RemoteViews(getPackageName(), R.layout.whisper_notification);
    v.setImageViewResource(R.id.whisper_notif_icon,
        android.R.drawable.ic_btn_speak_now);
    v.setTextColor(R.id.whisper_notif_title, main_color);
    v.setTextColor(R.id.whisper_notif_text, sub_color);
    v.setTextColor(R.id.whisper_notif_timer, main_color);
    v.setTextViewText(R.id.whisper_notif_title, getString(title_res));
    v.setTextViewText(R.id.whisper_notif_text, getString(text_res));
    v.setTextViewText(R.id.whisper_notif_timer, format_elapsed(elapsed_seconds()));
    v.setViewVisibility(R.id.whisper_notif_wave,
        show_wave ? View.VISIBLE : View.GONE);
    if (show_wave)
      v.setImageViewBitmap(R.id.whisper_notif_wave, wave_bitmap(main_color));
    return v;
  }

  private Bitmap wave_bitmap(int color)
  {
    float density = getResources().getDisplayMetrics().density;
    int w = Math.max(1, (int)(72 * density));
    int h = Math.max(1, (int)(32 * density));
    Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Canvas c = new Canvas(bm);
    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    p.setColor(color);
    float slot = w / (float)WAVE_BARS;
    float bw = Math.max(1f, slot * 0.5f);
    float cy = h / 2f;
    float max_half = h / 2f - 1f;
    float mid = (WAVE_BARS - 1) / 2f;
    for (int i = 0; i < WAVE_BARS; i++)
    {
      float level = _wave_levels[(_wave_pos + i) % WAVE_BARS];
      float edge = 1f - Math.abs(i - mid) / (mid + 1f);
      float wobble = 0.5f + 0.5f * (float)Math.sin(_wave_phase + i * 0.55f);
      float amp = Math.max(0.06f, level) * (0.35f + 0.65f * wobble);
      float half = Math.max(density, max_half * amp * (0.4f + 0.6f * edge));
      float cx = slot * (i + 0.5f);
      c.drawRoundRect(cx - bw / 2f, cy - half, cx + bw / 2f, cy + half,
          bw / 2f, bw / 2f, p);
    }
    return bm;
  }

  private void maybe_update_wave(float level)
  {
    long now = SystemClock.elapsedRealtime();
    if (now - _last_wave_ms < 150)
      return;
    _last_wave_ms = now;
    _wave_levels[_wave_pos] = level;
    _wave_pos = (_wave_pos + 1) % WAVE_BARS;
    _wave_phase += 0.6f;
    if (!_recording)
      return;
    try
    {
      NotificationManager nm =
        (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
      nm.notify(NOTIF_ID, recording_notification());
    }
    catch (Throwable t)
    {
      Log.e("WhisperService", "Could not update wave", t);
    }
  }

  private boolean start_foreground()
  {
    try
    {
      Notification n = recording_notification();
      if (VERSION.SDK_INT >= 29)
        startForeground(NOTIF_ID, n,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
      else
        startForeground(NOTIF_ID, n);
      return true;
    }
    catch (Throwable t)
    {
      Log.e("WhisperService", "Could not start foreground service", t);
      return false;
    }
  }

  private void refresh_recording_notification()
  {
    if (!_recording)
      return;
    try
    {
      NotificationManager nm =
        (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
      nm.notify(NOTIF_ID, recording_notification());
    }
    catch (Throwable t)
    {
      Log.e("WhisperService", "Could not update notification", t);
    }
  }

  private void update_foreground(int title_res)
  {
    try
    {
      _foreground_title_res = title_res;
      NotificationManager nm =
        (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
      nm.notify(NOTIF_ID, progress_notification(title_res));
    }
    catch (Throwable t)
    {
      Log.e("WhisperService", "Could not update notification", t);
    }
  }

  private void refresh_progress_notification()
  {
    try
    {
      NotificationManager nm =
        (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
      nm.notify(NOTIF_ID, progress_notification(_foreground_title_res));
    }
    catch (Throwable t)
    {
      Log.e("WhisperService", "Could not update notification", t);
    }
  }

  private void stop_foreground()
  {
    try { stopForeground(true); } catch (Throwable _t) {}
  }
}