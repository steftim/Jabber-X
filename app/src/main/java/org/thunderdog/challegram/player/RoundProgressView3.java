/*
 * This file is a part of JabberX
 * Copyright © 2014 (tgx-android@pm.me)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * File created on 24/06/2024
 */
package org.thunderdog.challegram.player;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;

import org.thunderdog.challegram.theme.ColorId;
import org.thunderdog.challegram.theme.Theme;
import org.thunderdog.challegram.tool.Paints;
import org.thunderdog.challegram.tool.Screen;

import me.vkryl.core.ColorUtils;
import me.vkryl.core.MathUtils;

public class RoundProgressView3 extends View {
  public static final int PADDING = 16;
  private static final int STROKE_WIDTH = 4;
  private static final int POINTER_RADIUS = 6;

  private final Paint strokePaintDefault;
  private final Paint strokePaintFilling;

  public RoundProgressView3(Context context) {
    super(context);
    strokePaintDefault = new Paint(Paints.videoStrokePaint());
    strokePaintFilling = new Paint(Paints.videoStrokePaint());
  }

  private float visualProgress;

  public void setVisualProgress (float progress) {
    if (this.visualProgress != progress) {
      this.visualProgress = progress;
      invalidate();
    }
  }

  public void setProgressColor (@ColorInt int color) {
    if (strokePaintDefault.getColor() != color) {
      strokePaintDefault.setColor(color);
      invalidate();
    }
  }

  private float lastDrawProgress;
  private float lastDrawStartPointerX, lastDrawStartPointerY, lastDrawEndPointerX, lastDrawEndPointerY;

  @Override
  protected void onDraw (@NonNull Canvas c) {
    final int viewWidth = getMeasuredWidth();
    final int viewHeight = getMeasuredHeight();
    final float progress = visualProgress;

    final int fillingColor = ColorUtils.fromToArgb(
      strokePaintDefault.getColor(),
      Theme.getColor(ColorId.fillingPositive),
      editFactor
    );

    strokePaintDefault.setStrokeWidth(Screen.dp(STROKE_WIDTH));

    strokePaintFilling.setStrokeWidth(Screen.dp(STROKE_WIDTH));
    strokePaintFilling.setColor(fillingColor);


    final int padding = Screen.dp(PADDING);
    final RectF rectF = Paints.getRectF();
    rectF.set(padding, padding, viewWidth - padding, viewHeight - padding);

    drawPart(c, rectF, 0f, progress * trimStartFactor, strokePaintDefault);
    drawPart(c, rectF, progress * trimEndFactor, progress, strokePaintDefault);
    drawPart(c, rectF, progress * trimStartFactor, progress * trimEndFactor, strokePaintFilling);

    pointAt(rectF, progress * trimStartFactor);
    c.drawCircle(lastDrawStartPointerX = point[0], lastDrawStartPointerY = point[1], Screen.dp(POINTER_RADIUS) * editFactor, Paints.fillingPaint(fillingColor));

    pointAt(rectF, progress * trimEndFactor);
    c.drawCircle(lastDrawEndPointerX = point[0], lastDrawEndPointerY = point[1], Screen.dp(POINTER_RADIUS) * editFactor, Paints.fillingPaint(fillingColor));

    this.lastDrawProgress = progress;
  }



  // The frame goes clockwise from the middle of its top side. Positions along it are from 0 to 1.

  private static final float[] CORNERS = {.125f, .375f, .625f, .875f};

  private final float[] point = new float[2];
  private final Path path = new Path();

  private void drawPart (Canvas c, RectF rect, float from, float to, Paint paint) {
    if (to <= from) {
      return;
    }
    path.reset();
    pointAt(rect, from);
    path.moveTo(point[0], point[1]);
    for (float corner : CORNERS) {
      if (from < corner && corner < to) {
        pointAt(rect, corner);
        path.lineTo(point[0], point[1]);
      }
    }
    pointAt(rect, to);
    path.lineTo(point[0], point[1]);
    c.drawPath(path, paint);
  }

  private void pointAt (RectF rect, float position) {
    final float distance = MathUtils.clamp(position) * 8f; // each half of a side is 1
    final float x, y;
    if (distance <= 1f) {
      x = distance; y = -1f;
    } else if (distance <= 3f) {
      x = 1f; y = distance - 2f;
    } else if (distance <= 5f) {
      x = 4f - distance; y = 1f;
    } else if (distance <= 7f) {
      x = -1f; y = 6f - distance;
    } else {
      x = distance - 8f; y = -1f;
    }
    point[0] = rect.centerX() + x * rect.width() / 2f;
    point[1] = rect.centerY() + y * rect.height() / 2f;
  }

  /** Position on the frame in the direction of the finger, in degrees: the whole frame is 360. */
  private static float angleAt (float dx, float dy) {
    final float max = Math.max(Math.abs(dx), Math.abs(dy));
    if (max == 0f) {
      return 0f;
    }
    final float x = dx / max, y = dy / max;
    final float distance;
    if (y == -1f) {
      distance = x >= 0f ? x : 8f + x;
    } else if (x == 1f) {
      distance = 2f + y;
    } else if (y == 1f) {
      distance = 4f - x;
    } else {
      distance = 6f - y;
    }
    return distance * 45f;
  }

  private float editFactor;

  public void setEditFactor (float editFactor) {
    if (this.editFactor != editFactor){
      this.editFactor = editFactor;
      invalidate();
    }
  }

  private float trimStartFactor = 0f, trimEndFactor = 1f;

  public void setTrimFactors (float start, float end) {
    if (captured != CAPTURED_NONE) {
      return;
    }

    this.trimStartFactor = start;
    this.trimEndFactor = end;
    invalidate();
  }

  public void reset () {
    this.trimStartFactor = 0f;
    this.trimEndFactor = 1f;
    this.visualProgress = 0f;
    this.editFactor = 0f;
  }





  public interface Delegate {
    void onTrimSliderDown (RoundProgressView3 view, float start, float end, boolean isEnd);
    void onTrimSliderMove (RoundProgressView3 view, float start, float end, boolean isEnd);
    void onTrimSliderUp (RoundProgressView3 view, float start, float end, boolean isEnd);
  }


  private static final int CAPTURED_NONE = 0;
  private static final int CAPTURED_START = 1;
  private static final int CAPTURED_END = 2;

  private Delegate delegate;
  private int captured;

  public void setDelegate (Delegate delegate) {
    this.delegate = delegate;
  }

  @Override
  public boolean onTouchEvent (MotionEvent event) {
    final int action = event.getAction();
    final float x = event.getX();
    final float y = event.getY();

    if (editFactor == 0) {
      captured = CAPTURED_NONE;
      return false;
    }

    switch (action) {
      case MotionEvent.ACTION_DOWN:
        if (MathUtils.distance(x, y, lastDrawEndPointerX, lastDrawEndPointerY) < Screen.dp(24)) {
          captured = CAPTURED_END;
          if (delegate != null) {
            delegate.onTrimSliderDown(this, trimStartFactor, trimEndFactor, true);
          }
          return true;
        }
        if (MathUtils.distance(x, y, lastDrawStartPointerX, lastDrawStartPointerY) < Screen.dp(24)) {
          captured = CAPTURED_START;
          if (delegate != null) {
            delegate.onTrimSliderDown(this, trimStartFactor, trimEndFactor, false);
          }
          return true;
        }
        break;
      case MotionEvent.ACTION_MOVE:
        float angle = angleAt(x - getMeasuredWidth() / 2f, y - getMeasuredHeight() / 2f);

        if (captured == CAPTURED_END) {
          final float angleStart = 360 * visualProgress * trimStartFactor;
          final float angleEnd = 360 * visualProgress;

          if (!(angleStart <= angle && angle <= angleEnd)) {
            final float distanceToStart = angleDistance(angleStart, angle);
            final float distanceToEnd = angleDistance(angleEnd, angle);
            angle = (distanceToStart < distanceToEnd) ? angleStart : angleEnd;
          }

          trimEndFactor = angle / (360f * visualProgress);
          if (delegate != null) {
            delegate.onTrimSliderMove(this, trimStartFactor, trimEndFactor, true);
          }
          invalidate();
          return true;
        }

        if (captured == CAPTURED_START) {
          final float angleStart = 0;
          final float angleEnd = 360 * visualProgress * trimEndFactor;

          if (!(angleStart <= angle && angle <= angleEnd)) {
            final float distanceToStart = angleDistance(angleStart, angle);
            final float distanceToEnd = angleDistance(angleEnd, angle);
            angle = (distanceToStart < distanceToEnd) ? angleStart : angleEnd;
          }

          trimStartFactor = angle / (360f * visualProgress);
          if (delegate != null) {
            delegate.onTrimSliderMove(this, trimStartFactor, trimEndFactor, false);
          }
          invalidate();
          return true;
        }

        break;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
        if (captured != CAPTURED_NONE) {
          /*updateSeekRunnable.cancelIfScheduled();
          if (controller != null) {
            controller.seekTo(MathUtils.clamp(visualProgress), true);
          }
          if (seekCaught != null) {
            seekCaught.requestDisallowInterceptTouchEvent(false);
          }*/

          if (delegate != null) {
            delegate.onTrimSliderUp(this, trimStartFactor, trimEndFactor, captured == CAPTURED_END);
          }
          captured = CAPTURED_NONE;
          return true;
        }
    }

    return false;
  }

  private static float angleDistance (float angle1, float angle2) {
    final float distance = Math.abs(angle1 - angle2);
    return distance > 180 ? 360 - distance : distance;
  }

}
