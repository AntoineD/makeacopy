/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.batch;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.BuildConfig;
import de.schliweb.makeacopy.ml.corners.CornerDetectorFactory;
import de.schliweb.makeacopy.ml.corners.DetectionResult;
import de.schliweb.makeacopy.ml.corners.EdgeSnapCornerRefiner;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.crop.TrapezoidSelectionView;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.image.ImageOps;

/**
 * Corner detection chain of the crop screen, shared by the batch pipeline and the framing editor:
 * downscale to {@link ImageOps#DETECTION_MAX_EDGE} → DocQuad → scale back → clamp → validity check
 * → edge-snap refinement on the full-resolution bitmap. Mirrors {@code
 * TrapezoidSelectionView.detectCornersWithBudget}; keep in sync. Unlike there, an unsure detection
 * is dropped. Blocking; call off the main thread.
 */
public final class BatchCornerDetector {

  private static final String TAG = "BatchCornerDetector";

  /**
   * Below this DocQuad confidence a detection counts as "no document". On an image without a page
   * the model still returns a quad, at a confidence of about 0; the crop screen shows it for
   * correction, batch mode would crop with it unseen. Same value as the live outline ({@code
   * ThrottledDocQuadLiveDetector.MIN_LIVE_CONFIDENCE}); keep in sync.
   */
  static final double MIN_CONFIDENCE = 0.1;

  /** The detection could not run, which says nothing about the picture. */
  public static final class DetectionFailedException extends Exception {
    DetectionFailedException(Throwable cause) {
      super("corner detection failed", cause);
    }
  }

  /** Optional per-stage timings (ms) filled by {@link #detect(Bitmap, Bitmap, float, Timings)}. */
  public static final class Timings {
    public long docQuadMs;
    public long refineMs;
  }

  private final Context app;
  private final DocQuadRunner docQuadRunner;

  public BatchCornerDetector(@NonNull Context ctx, @NonNull DocQuadRunner docQuadRunner) {
    this.app = ctx.getApplicationContext();
    this.docQuadRunner = docQuadRunner;
  }

  /** True if the detection's confidence is known and below {@link #MIN_CONFIDENCE}. */
  static boolean isUnsure(@NonNull DetectionResult r) {
    return r.confidence != null && r.confidence < MIN_CONFIDENCE;
  }

  /** {@code bmp} scaled down by {@code scale}; {@code bmp} itself when {@code scale} is 1. */
  static Bitmap prescale(@NonNull Bitmap bmp, float scale) {
    if (scale >= 1f) return bmp;
    return Bitmap.createScaledBitmap(
        bmp, Math.round(bmp.getWidth() * scale), Math.round(bmp.getHeight() * scale), true);
  }

  /**
   * Corners TL,TR,BR,BL in the pixel coordinates of {@code bmp}, or {@code null}. Creates (and
   * recycles) its own downscaled copy.
   */
  @Nullable
  public Point[] detect(@NonNull Bitmap bmp) {
    float s = ImageOps.detectionScale(bmp.getWidth(), bmp.getHeight());
    Bitmap work = bmp;
    try {
      work = prescale(bmp, s);
      return detect(bmp, work, s, null);
    } catch (Throwable t) {
      Log.w(TAG, "detection failed", t);
      return null;
    } finally {
      if (work != bmp && !work.isRecycled()) work.recycle();
    }
  }

  /**
   * Like {@link #detect(Bitmap)} with a caller-provided downscaled copy, which is not recycled.
   *
   * @param full the full-resolution bitmap (corners are returned in its pixels; edge-snap
   *     refinement runs on it)
   * @param prescaled {@code full} scaled by {@code scale} (may be {@code full} itself when {@code
   *     scale} is 1)
   * @param scale {@code prescaled} size / {@code full} size, see {@link ImageOps#detectionScale}
   * @param t receives the stage durations, if not {@code null}
   * @throws DetectionFailedException if no corners were obtained because the detection failed
   */
  @Nullable
  public Point[] detect(
      @NonNull Bitmap full, @NonNull Bitmap prescaled, float scale, @Nullable Timings t)
      throws DetectionFailedException {
    try {
      int w = full.getWidth();
      int h = full.getHeight();
      long t0 = SystemClock.elapsedRealtime();
      DetectionResult r;
      try {
        r = CornerDetectorFactory.forCrop(app, docQuadRunner).detect(prescaled, app);
      } finally {
        if (t != null) t.docQuadMs = SystemClock.elapsedRealtime() - t0;
      }
      if (r == null) return null;
      if (!r.success || isUnsure(r)) {
        Log.i(TAG, "detection ignored, confidence " + r.confidence);
        return nothing(r);
      }
      Point[] corners = TrapezoidSelectionView.pointsFromDetectionResult(r);
      if (corners == null) return nothing(r);
      TrapezoidSelectionView.scaleImageQuadToOriginal(corners, scale);
      TrapezoidSelectionView.clampImageQuadToBounds(corners, w, h);
      if (!TrapezoidSelectionView.isValidImageQuad(corners, w, h)) {
        Log.w(TAG, "Detected quad is invalid or degenerate");
        return nothing(r);
      }
      if (BuildConfig.FEATURE_CORNER_REFINEMENT) {
        long t1 = SystemClock.elapsedRealtime();
        try {
          corners = EdgeSnapCornerRefiner.refine(full, corners);
        } finally {
          if (t != null) t.refineMs = SystemClock.elapsedRealtime() - t1;
        }
      }
      return corners;
    } catch (DetectionFailedException e) {
      throw e;
    } catch (Throwable e) {
      Log.w(TAG, "detection failed", e);
      throw new DetectionFailedException(e);
    }
  }

  /** No corners: nothing found, unless a part of the detection did not run. */
  @Nullable
  static Point[] nothing(@NonNull DetectionResult r) throws DetectionFailedException {
    if (r.isError()) throw new DetectionFailedException(null);
    return null;
  }
}
