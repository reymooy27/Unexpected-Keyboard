package juloo.keyboard2;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build.VERSION;
import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.InputConnection;
import android.widget.Toast;

final class WhisperDictation implements WhisperService.Listener
{
  private final Keyboard2 _ims;
  private final Handler _ui = new Handler(Looper.getMainLooper());
  private volatile boolean _attached = true;

  WhisperDictation(Keyboard2 ims)
  {
    _ims = ims;
    WhisperService.listener = this;
    WhisperLog.w(ims, "controller created");
  }

  void toggle()
  {
    synchronized (this)
    {
      WhisperLog.w(_ims, "toggle recording=" + WhisperService.recording
          + " busy=" + WhisperService.busy + " attached=" + _attached);
      if (WhisperService.recording)
      {
        send(WhisperService.ACTION_STOP);
        return;
      }
      if (WhisperService.busy)
      {
        toast(R.string.toast_whisper_busy);
        return;
      }
      if (!has_permission())
      {
        request_permission();
        return;
      }
      _attached = true;
      WhisperService.set_keyboard_visible(true);
      send(WhisperService.ACTION_START);
    }
  }

  private void send(String action)
  {
    try
    {
      Intent i = new Intent(_ims, WhisperService.class).setAction(action);
      if (WhisperService.ACTION_START.equals(action) && VERSION.SDK_INT >= 26)
        _ims.startForegroundService(i);
      else
        _ims.startService(i);
    }
    catch (Throwable t)
    {
      WhisperLog.w(_ims, "send " + action + " failed " + t);
    }
  }

  void detach()
  {
    WhisperLog.w(_ims, "controller detach");
    _attached = false;
    WhisperService.set_keyboard_visible(false);
  }

  void attach()
  {
    WhisperLog.w(_ims, "controller attach recording=" + WhisperService.recording
        + " busy=" + WhisperService.busy);
    _attached = true;
    WhisperService.set_keyboard_visible(true);
    WhisperService.preload(_ims);
    int status = WhisperService.current_status();
    if (status != 0)
    {
      _ims.set_whisper_status(status, false);
      long elapsed = WhisperService.current_elapsed_seconds();
      if (elapsed >= 0)
        _ims.set_whisper_elapsed(elapsed);
    }
  }

  void shutdown()
  {
    WhisperLog.w(_ims, "controller shutdown");
    _attached = false;
    WhisperService.set_keyboard_visible(false);
    if (WhisperService.listener == this)
      WhisperService.listener = null;
  }

  public void whisper_status(int res_id, boolean auto_hide)
  {
    if (!_attached)
      return;
    _ui.post(() -> {
      if (_attached)
        _ims.set_whisper_status(res_id, auto_hide);
    });
  }

  public void whisper_partial(String text)
  {
    if (!_attached)
      return;
    _ui.post(() -> {
      if (_attached)
        _ims.set_whisper_text(text);
    });
  }

  public void whisper_elapsed(long seconds)
  {
    if (!_attached)
      return;
    _ui.post(() -> {
      if (_attached)
        _ims.set_whisper_elapsed(seconds);
    });
  }

  public void whisper_level(float level)
  {
    if (!_attached)
      return;
    _ui.post(() -> {
      if (_attached)
        _ims.set_whisper_level(level);
    });
  }

  public void whisper_result(String text)
  {
    WhisperLog.w(_ims, "result attached=" + _attached + " len=" + text.length());
    _ui.post(() -> {
      if (_attached)
      {
        InputConnection ic = _ims.getCurrentInputConnection();
        if (ic != null)
        {
          try
          {
            ic.commitText(text, 1);
            return;
          }
          catch (Throwable _t) {}
        }
      }
      WhisperService.copy_and_notify(_ims, text);
    });
  }

  private boolean has_permission()
  {
    if (VERSION.SDK_INT >= 23
        && _ims.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED)
      return false;
    return VERSION.SDK_INT < 33
      || _ims.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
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

  private void toast(int res_id)
  {
    _ui.post(() -> Toast.makeText(_ims, res_id, Toast.LENGTH_SHORT).show());
  }
}