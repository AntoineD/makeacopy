/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.batch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.utils.geom.Point;

/**
 * Read-only overlay showing a captured page (fit-center) with the quad used for cropping. Owns the
 * bitmap it is given and recycles it when replaced or cleared. Main thread only.
 */
public class DetectionPreviewView extends View {

  private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG); // dark halo under the line
  private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint labelBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path path = new Path();
  private final RectF dst = new RectF();

  @Nullable private Bitmap bitmap;
  @Nullable private Point[] corners;
  @Nullable private String label;
  private float labelWidth;
  private final float density;

  public DetectionPreviewView(Context context) {
    this(context, null);
  }

  public DetectionPreviewView(Context context, @Nullable AttributeSet attrs) {
    super(context, attrs);
    density = getResources().getDisplayMetrics().density;
    linePaint.setStyle(Paint.Style.STROKE);
    linePaint.setStrokeWidth(3f * density);
    outlinePaint.setStyle(Paint.Style.STROKE);
    outlinePaint.setStrokeWidth(5f * density);
    outlinePaint.setColor(Color.BLACK);
    dotPaint.setStyle(Paint.Style.FILL);
    labelPaint.setColor(Color.WHITE);
    labelPaint.setTextSize(16f * density);
    labelPaint.setShadowLayer(3f, 1f, 1f, Color.BLACK);
    labelBgPaint.setColor(Color.argb(180, 0, 0, 0));
    setClickable(false);
    setFocusable(false);
  }

  /**
   * Shows {@code bmp} with {@code quad} (in bmp pixels); recycles the previous bitmap.
   *
   * @param color outline and corner color
   * @param label optional text in the top-left corner
   */
  public void show(
      @NonNull Bitmap bmp, @NonNull Point[] quad, @ColorInt int color, @Nullable String label) {
    recyclePrevious();
    bitmap = bmp;
    corners = quad;
    this.label = label;
    labelWidth = label != null ? labelPaint.measureText(label) : 0f;
    linePaint.setColor(color);
    dotPaint.setColor(color);
    setVisibility(VISIBLE);
    invalidate();
  }

  /** Hides the view and recycles the bitmap. */
  public void clear() {
    recyclePrevious();
    setVisibility(GONE);
    invalidate();
  }

  private void recyclePrevious() {
    Bitmap old = bitmap;
    bitmap = null;
    corners = null;
    label = null;
    labelWidth = 0f;
    if (old != null && !old.isRecycled()) old.recycle();
  }

  @Override
  protected void onDraw(@NonNull Canvas c) {
    Bitmap b = bitmap;
    Point[] q = corners;
    if (b == null || b.isRecycled() || q == null || getWidth() == 0 || getHeight() == 0) return;
    float scale = Math.min(getWidth() / (float) b.getWidth(), getHeight() / (float) b.getHeight());
    float w = b.getWidth() * scale;
    float h = b.getHeight() * scale;
    float left = (getWidth() - w) / 2f;
    float top = (getHeight() - h) / 2f;
    dst.set(left, top, left + w, top + h);
    c.drawBitmap(b, null, dst, bitmapPaint);

    path.reset();
    for (int i = 0; i < 4; i++) {
      float x = left + (float) q[i].x * scale;
      float y = top + (float) q[i].y * scale;
      if (i == 0) path.moveTo(x, y);
      else path.lineTo(x, y);
    }
    path.close();
    c.drawPath(path, outlinePaint);
    c.drawPath(path, linePaint);
    float r = 7f * density;
    for (int i = 0; i < 4; i++) {
      c.drawCircle(left + (float) q[i].x * scale, top + (float) q[i].y * scale, r, dotPaint);
    }

    if (label != null) {
      float pad = 6f * density;
      float tw = labelWidth;
      float th = labelPaint.getTextSize();
      c.drawRect(left, top, left + tw + 2 * pad, top + th + 2 * pad, labelBgPaint);
      c.drawText(label, left + pad, top + pad + th * 0.85f, labelPaint);
    }
  }
}
