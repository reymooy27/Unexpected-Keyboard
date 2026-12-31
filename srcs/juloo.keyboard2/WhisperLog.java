package juloo.keyboard2;

import android.content.Context;
import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class WhisperLog
{
  static void w(Context ctx, String msg)
  {
    try
    {
      File dir = ctx.getExternalFilesDir(null);
      if (dir == null)
        dir = ctx.getFilesDir();
      if (dir == null)
        return;
      File f = new File(dir, "whisper.log");
      if (f.length() > 500_000)
        f.delete();
      String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        .format(new Date()) + " " + msg + "\n";
      try (FileWriter fw = new FileWriter(f, true))
      {
        fw.write(line);
      }
    }
    catch (Throwable _t) {}
  }

  private WhisperLog() {}
}