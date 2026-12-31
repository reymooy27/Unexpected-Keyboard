package juloo.keyboard2;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

public class WhisperWaveView extends View
{
  private static final int BARS = 19;

  private final Paint _paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private float _level = 0f;
  private float _phase = 0f;
  private boolean _active = false;

  private final Runnable _tick = new Runnable() {
    public void run()
    {
      if (!_active)
        return;
      _phase += 0.22f;
      invalidate();
      postOnAnimation(this);
    }
  };

  public WhisperWaveView(Context context, AttributeSet attrs)
  {
    super(context, attrs);
    TypedValue tv = new TypedValue();
    getContext().getTheme().resolveAttribute(R.attr.colorLabelActivated, tv, true);
    _paint.setColor(tv.data);
  }

  void setLevel(float level)
  {
    _level = Math.max(0f, Math.min(1f, level));
  }

  void setActive(boolean active)
  {
    if (_active == active)
      return;
    _active = active;
    if (active)
    {
      postOnAnimation(_tick);
    }
    else
    {
      removeCallbacks(_tick);
      _level = 0f;
      invalidate();
    }
  }

  @Override
  protected void onAttachedToWindow()
  {
    super.onAttachedToWindow();
    if (_active)
    {
      removeCallbacks(_tick);
      postOnAnimation(_tick);
    }
  }

  @Override
  protected void onDetachedFromWindow()
  {
    removeCallbacks(_tick);
    super.onDetachedFromWindow();
  }

  @Override
  protected void onDraw(Canvas canvas)
  {
    int w = getWidth();
    int h = getHeight();
    if (w == 0 || h == 0)
      return;
    float slot = w / (float)BARS;
    float bw = slot * 0.55f;
    float cy = h / 2f;
    float max_half = h / 2f - 1f;
    float mid = (BARS - 1) / 2f;
    for (int i = 0; i < BARS; i++)
    {
      float edge = 1f - Math.abs(i - mid) / (mid + 1f);
      float wobble = 0.5f + 0.5f * (float)Math.sin(_phase + i * 0.55f);
      float amp = Math.max(0.06f, _level) * (0.35f + 0.65f * wobble);
      float half = Math.max(1.5f, max_half * amp * (0.4f + 0.6f * edge));
      float cx = slot * (i + 0.5f);
      canvas.drawRoundRect(cx - bw / 2f, cy - half, cx + bw / 2f, cy + half,
          bw / 2f, bw / 2f, _paint);
    }
  }
}
