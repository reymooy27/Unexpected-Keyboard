package juloo.keyboard2;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build.VERSION;
import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.InputConnection;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

final class WhisperDictation
{
  static final String MODEL_ASSET = "ggml-small-id-q8_0.bin";
  static final long MODEL_SIZE = 264464624L;
  static final String LANGUAGE = "id";
  private static final int SAMPLE_RATE = 16000;
  private static final int THREADS = Math.max(1,
      Math.min(4, Runtime.getRuntime().availableProcessors()));
  private static final int NOTIF_ID = 1;
  private static final String CHANNEL_ID = "whisper_dictation";

  private final Keyboard2 _ims;
  private final Handler _ui = new Handler(Looper.getMainLooper());
  private volatile boolean _recording = false;
  private volatile boolean _busy = false;
  private volatile boolean _stop_requested = false;
  private volatile AudioRecord _audio = null;
  private final AtomicBoolean _cancel = new AtomicBoolean(false);

  WhisperDictation(Keyboard2 ims)
  {
    _ims = ims;
  }

  void toggle()
  {
    synchronized (this)
    {
      if (_recording)
      {
        stop_recording();
        return;
      }
      if (_busy)
      {
        toast(R.string.toast_whisper_busy);
        return;
      }
      if (!has_permission())
      {
        request_permission();
        return;
      }
      start();
    }
  }

  void cancel()
  {
    _cancel.set(true);
    _stop_requested = true;
    _recording = false;
    AudioRecord ar = _audio;
    if (ar != null)
    {
      try { ar.stop(); } catch (Throwable _t) {}
    }
    status(0, false);
  }

  private void status(int res_id, boolean auto_hide)
  {
    _ui.post(() -> _ims.set_whisper_status(res_id, auto_hide));
  }

  private boolean has_permission()
  {
    return VERSION.SDK_INT < 23
      || _ims.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
          == PackageManager.PERMISSION_GRANTED;
  }

  private void request_permission()
  {
    toast(R.string.toast_whisper_permission);
    Intent i = new Intent(_ims, LauncherActivity.class);
    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    i.putExtra(LauncherActivity.EXTRA_REQUEST_RECORD_AUDIO, true);
    _ims.startActivity(i);
  }

  private void start()
  {
    _cancel.set(false);
    _stop_requested = false;
    _recording = true;
    _busy = true;
    start_foreground();
    status(R.string.status_whisper_recording, false);
    new Thread(this::run, "whisper-dictation").start();
  }

  private void stop_recording()
  {
    _recording = false;
    _stop_requested = true;
    AudioRecord ar = _audio;
    if (ar != null)
    {
      try { ar.stop(); } catch (Throwable _t) {}
    }
  }

  private void run()
  {
    File pcm = new File(_ims.getCacheDir(), "whisper_rec.pcm");
    AudioRecord ar = null;
    try
    {
      int min_buf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
          SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT, Math.max(6400, min_buf * 2));
      if (ar.getState() != AudioRecord.STATE_INITIALIZED)
        throw new IOException("Microphone unavailable");
      _audio = ar;
      ar.startRecording();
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
            final float level = Math.min(1f, rms * 5f);
            _ui.post(() -> _ims.set_whisper_level(level));
          }
        }
      }
      _recording = false;
      if (_cancel.get())
        return;
      long samples = pcm.length() / 2;
      if (samples <= 0)
      {
        status(R.string.status_whisper_empty, true);
        return;
      }
      File dest = new File(_ims.getFilesDir(), MODEL_ASSET);
      if (dest.length() != MODEL_SIZE)
      {
        status(R.string.status_whisper_preparing, false);
        update_foreground(R.string.notification_whisper_transcribing);
      }
      File model = ensure_model(dest);
      status(R.string.status_whisper_transcribing, false);
      update_foreground(R.string.notification_whisper_transcribing);
      String text = WhisperNative.transcribeNative(model.getAbsolutePath(),
          pcm.getAbsolutePath(), 0, (int)Math.min(samples, Integer.MAX_VALUE),
          LANGUAGE, THREADS, _cancel);
      if (text != null)
        text = text.trim();
      if (text == null || text.isEmpty())
      {
        if (!_cancel.get())
          status(R.string.status_whisper_empty, true);
        return;
      }
      status(R.string.status_whisper_done, true);
      final String result = text;
      _ui.post(() -> {
        InputConnection ic = _ims.getCurrentInputConnection();
        if (ic != null)
          ic.commitText(result, 1);
      });
    }
    catch (Throwable _t)
    {
      if (!_cancel.get())
        status(R.string.status_whisper_error, true);
    }
    finally
    {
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
      _busy = false;
      pcm.delete();
      if (_cancel.get())
        status(0, false);
      stop_foreground();
    }
  }

  private File ensure_model(File dest) throws IOException
  {
    if (dest.length() == MODEL_SIZE)
      return dest;
    File tmp = new File(_ims.getFilesDir(), MODEL_ASSET + ".tmp");
    InputStream in = _ims.getAssets().open(MODEL_ASSET);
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
    if (tmp.length() != MODEL_SIZE)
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

  private Notification.Builder notification_builder()
  {
    Notification.Builder b;
    if (VERSION.SDK_INT >= 26)
    {
      NotificationManager nm =
        (NotificationManager)_ims.getSystemService(Context.NOTIFICATION_SERVICE);
      nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
            "Whisper dictation", NotificationManager.IMPORTANCE_LOW));
      b = new Notification.Builder(_ims, CHANNEL_ID);
    }
    else
    {
      b = new Notification.Builder(_ims);
    }
    return b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setOngoing(true);
  }

  private void start_foreground()
  {
    try
    {
      Notification n = notification_builder()
        .setContentTitle(_ims.getString(R.string.notification_whisper_recording))
        .setContentText(_ims.getString(R.string.notification_whisper_recording_text))
        .build();
      if (VERSION.SDK_INT >= 29)
        _ims.startForeground(NOTIF_ID, n,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
      else
        _ims.startForeground(NOTIF_ID, n);
    }
    catch (Throwable _t) {}
  }

  private void update_foreground(int title_res)
  {
    try
    {
      Notification n = notification_builder()
        .setContentTitle(_ims.getString(title_res))
        .build();
      NotificationManager nm =
        (NotificationManager)_ims.getSystemService(Context.NOTIFICATION_SERVICE);
      nm.notify(NOTIF_ID, n);
    }
    catch (Throwable _t) {}
  }

  private void stop_foreground()
  {
    try { _ims.stopForeground(true); } catch (Throwable _t) {}
  }

  private void toast(int res_id)
  {
    _ui.post(() -> Toast.makeText(_ims, res_id, Toast.LENGTH_SHORT).show());
  }
}
