/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.camera;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.ImageProxy;
import androidx.camera.view.PreviewView;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.image.raster.Nv21;
import java.nio.ByteBuffer;

/**
 * Frame conversion and coordinate mapping for the live corner preview, shared by the camera screen
 * and the batch scan screen. Extracted unchanged from {@link CameraFragment}.
 */
public final class LiveFrameMapper {
  private static final String TAG = "LiveFrameMapper";

  // Live-overlay tuning shared by the camera screen and the batch scan screen.
  /** Minimum time between two analysed frames (~5-6 FPS). */
  public static final long LIVE_ANALYSIS_INTERVAL_MS = 180L;

  /** Consecutive valid frames before the overlay appears. */
  public static final int OVERLAY_SHOW_AFTER_VALID = 2;

  /** Consecutive invalid frames before the overlay is hidden again. */
  public static final int OVERLAY_HIDE_AFTER_INVALID = 3;

  /** Corner smoothing factor; higher = more reactive (0..1). */
  public static final float CORNER_EMA_ALPHA = 0.25f;

  // ThreadLocal because CameraX analyzer runs on a dedicated background thread.
  @SuppressWarnings("ThreadLocalUsage") // intentional: reuse buffers on the analyzer thread
  private static final ThreadLocal<byte[]> nv21ReuseBuffer = new ThreadLocal<>();

  private LiveFrameMapper() {}

  /**
   * Maps detected corner points from the upright analysis-bitmap coordinate space to overlay
   * coordinates on top of the {@link PreviewView} (which uses {@code FIT_CENTER}).
   *
   * <p>The detection bitmap is produced from the full analysis buffer, but — now that all use cases
   * share a common {@link ViewPort} — the preview only renders the cropped field of view. When a
   * {@code cropRect} (already expressed in upright-bitmap space) is supplied, the FIT_CENTER
   * scaling is computed against that visible region instead of the whole bitmap, so the overlay
   * stays aligned with the preview on devices whose analysis crop is a true subset of the buffer.
   * When {@code cropRect} is {@code null}, the full bitmap is used (previous behaviour).
   *
   * @param src the detected corner points in upright-bitmap coordinates
   * @param vw width of the {@link PreviewView}
   * @param vh height of the {@link PreviewView}
   * @param bmpW width of the upright analysis bitmap
   * @param bmpH height of the upright analysis bitmap
   * @param cropRect the visible (preview) region in upright-bitmap space, or {@code null}
   * @return mapped overlay points, or {@code null} if the view/bitmap is not measurable yet
   */
  public static PointF[] mapToOverlayPoints(
      Point[] src, int vw, int vh, int bmpW, int bmpH, @Nullable RectF cropRect) {
    if (vw <= 0 || vh <= 0 || bmpW <= 0 || bmpH <= 0) return null;

    // Visible region in upright-bitmap space: the preview crop when available, else the full
    // bitmap.
    float regionLeft = 0f;
    float regionTop = 0f;
    float regionW = bmpW;
    float regionH = bmpH;
    if (cropRect != null && cropRect.width() > 0 && cropRect.height() > 0) {
      regionLeft = cropRect.left;
      regionTop = cropRect.top;
      regionW = cropRect.width();
      regionH = cropRect.height();
    }

    float sx = vw / regionW;
    float sy = vh / regionH;
    float scale = Math.min(sx, sy);
    float contentW = regionW * scale;
    float contentH = regionH * scale;
    float offX = (vw - contentW) * 0.5f;
    float offY = (vh - contentH) * 0.5f;
    PointF[] out = new PointF[4];
    for (int i = 0; i < 4; i++) {
      float x = (float) src[i].x;
      float y = (float) src[i].y;
      out[i] = new PointF(offX + (x - regionLeft) * scale, offY + (y - regionTop) * scale);
    }
    return out;
  }

  /**
   * Computes the visible preview crop region in the upright analysis-bitmap coordinate space.
   *
   * <p>The analysis bitmap is built from the full {@link ImageProxy} buffer (then downscaled and
   * rotated to be upright), whereas the {@link PreviewView} — sharing a common {@link ViewPort} —
   * only shows {@link ImageProxy#getCropRect()}. This helper applies the same downscale and 90°
   * rotation transforms to that crop rectangle so it lines up with the detected corner coordinates.
   *
   * @param image the analysis frame
   * @param maxSize the detection max edge used by {@link #yuvToBitmapUprightSmall}
   * @param bmpW width of the resulting upright bitmap
   * @param bmpH height of the resulting upright bitmap
   * @return the crop region in upright-bitmap space, or {@code null} when the crop covers the whole
   *     buffer (no adjustment needed) or cannot be determined
   */
  @Nullable
  public static RectF computeUprightCropRect(
      @NonNull ImageProxy image, int maxSize, int bmpW, int bmpH) {
    Rect crop = image.getCropRect();
    int w = image.getWidth();
    int h = image.getHeight();
    if (crop == null || w <= 0 || h <= 0) return null;
    // Full-buffer crop → preview shows the whole bitmap, keep previous (full-bitmap) mapping.
    if (crop.left <= 0 && crop.top <= 0 && crop.right >= w && crop.bottom >= h) return null;

    // Resized (pre-rotation) bitmap dimensions, as Nv21.toUprightArgb scales.
    int[] resized = Nv21.uprightSize(w, h, 0, maxSize);
    int rw = resized[0];
    int rh = resized[1];
    float sx = rw / (float) w;
    float sy = rh / (float) h;
    float cl = crop.left * sx;
    float ct = crop.top * sy;
    float cr = crop.right * sx;
    float cb = crop.bottom * sy;

    int rot = ((image.getImageInfo().getRotationDegrees() % 360) + 360) % 360;
    RectF out;
    switch (rot) {
      case 90: // ROTATE_90_CLOCKWISE: upright dims = (rh, rw)
        out = new RectF(rh - cb, cl, rh - ct, cr);
        break;
      case 180:
        out = new RectF(rw - cr, rh - cb, rw - cl, rh - ct);
        break;
      case 270: // ROTATE_90_COUNTERCLOCKWISE: upright dims = (rh, rw)
        out = new RectF(ct, rw - cr, cb, rw - cl);
        break;
      default:
        out = new RectF(cl, ct, cr, cb);
        break;
    }
    // Clamp to the actual upright bitmap bounds to guard against rounding.
    out.left = Math.max(0f, Math.min(out.left, bmpW));
    out.top = Math.max(0f, Math.min(out.top, bmpH));
    out.right = Math.max(0f, Math.min(out.right, bmpW));
    out.bottom = Math.max(0f, Math.min(out.bottom, bmpH));
    if (out.width() <= 0 || out.height() <= 0) return null;
    return out;
  }

  /**
   * The frame as a small upright ARGB_8888 bitmap (long side at most {@code maxSize}), converted
   * from NV21 in one pass without a JPEG round trip.
   */
  public static Bitmap yuvToBitmapUprightSmall(@NonNull ImageProxy image, int maxSize) {
    try {
      byte[] nv21 = toNv21(image);
      if (nv21 == null) return null;
      int w = image.getWidth();
      int h = image.getHeight();
      int rot = image.getImageInfo().getRotationDegrees();
      int[] size = Nv21.uprightSize(w, h, rot, maxSize);
      int[] argb = Nv21.toUprightArgb(nv21, w, h, rot, maxSize);
      return Bitmap.createBitmap(argb, size[0], size[1], Bitmap.Config.ARGB_8888);
    } catch (Exception e) {
      Log.w(TAG, "yuvToBitmapUprightSmall failed: " + e.getMessage(), e);
      return null;
    }
  }

  private static byte[] toNv21(@NonNull ImageProxy image) {
    ImageProxy.PlaneProxy[] planes = image.getPlanes();
    int width = image.getWidth();
    int height = image.getHeight();
    int needed = width * height * 3 / 2;
    byte[] out = nv21ReuseBuffer.get();
    if (out == null || out.length < needed) {
      out = new byte[needed];
      nv21ReuseBuffer.set(out);
    }
    int offset = 0;

    // ----- Y -----
    ByteBuffer yBuf = planes[0].getBuffer();
    int yRowStride = planes[0].getRowStride();
    int yPixStride = planes[0].getPixelStride();

    if (yPixStride == 1 && yRowStride == width) {
      // Fast path: tightly packed
      yBuf.rewind();
      yBuf.get(out, 0, width * height);
      offset = width * height;
    } else {
      // General path
      for (int row = 0; row < height; row++) {
        int yPos = row * yRowStride;
        for (int col = 0; col < width; col++) {
          out[offset++] = yBuf.get(yPos + col * yPixStride);
        }
      }
    }

    // ----- UV → NV21 (VU interleaved) -----
    ByteBuffer uBuf = planes[1].getBuffer();
    ByteBuffer vBuf = planes[2].getBuffer();
    int uRowStride = planes[1].getRowStride();
    int uPixStride = planes[1].getPixelStride();
    int vRowStride = planes[2].getRowStride();
    int vPixStride = planes[2].getPixelStride();

    int chromaHeight = height / 2;
    int chromaWidth = width / 2;

    // There is no guaranteed tight-pack for UV, so we stay on the safe per-pixel path
    for (int row = 0; row < chromaHeight; row++) {
      int uRowStart = row * uRowStride;
      int vRowStart = row * vRowStride;
      for (int col = 0; col < chromaWidth; col++) {
        int uIndex = uRowStart + col * uPixStride;
        int vIndex = vRowStart + col * vPixStride;
        byte u = uBuf.get(uIndex);
        byte v = vBuf.get(vIndex);
        out[offset++] = v; // NV21 = V then U
        out[offset++] = u;
      }
    }
    return out;
  }
}
