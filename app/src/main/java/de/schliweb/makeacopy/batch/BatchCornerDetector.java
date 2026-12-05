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
 * TrapezoidSelectionView.detectCornersWithBudget}; keep in sync. Blocking; call off the main
 * thread.
 */
public final class BatchCornerDetector {

  private static final String TAG = "BatchCornerDetector";

  private final Context app;
  private final DocQuadRunner docQuadRunner;

  public BatchCornerDetector(@NonNull Context ctx, @NonNull DocQuadRunner docQuadRunner) {
    this.app = ctx.getApplicationContext();
    this.docQuadRunner = docQuadRunner;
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
      if (s < 1f) {
        work =
            Bitmap.createScaledBitmap(
                bmp, Math.round(bmp.getWidth() * s), Math.round(bmp.getHeight() * s), true);
      }
      return detect(bmp, work, s);
    } catch (Throwable t) {
      Log.w(TAG, "detection failed", t);
      return null;
    } finally {
      if (work != bmp && !work.isRecycled()) work.recycle();
    }
  }

  /**
   * Like {@link #detect(Bitmap)} with a caller-provided downscaled copy; {@code prescaled} is not
   * recycled.
   *
   * @param full the full-resolution bitmap (corners are returned in its pixels; edge-snap
   *     refinement runs on it)
   * @param prescaled {@code full} scaled by {@code scale} (may be {@code full} itself when {@code
   *     scale} is 1)
   * @param scale {@code prescaled} size / {@code full} size, see {@link ImageOps#detectionScale}
   */
  @Nullable
  public Point[] detect(@NonNull Bitmap full, @NonNull Bitmap prescaled, float scale) {
    try {
      int w = full.getWidth();
      int h = full.getHeight();
      DetectionResult r = CornerDetectorFactory.forCrop(app, docQuadRunner).detect(prescaled, app);
      if (r == null || !r.success) return null;
      Point[] corners = TrapezoidSelectionView.pointsFromDetectionResult(r);
      if (corners == null) return null;
      TrapezoidSelectionView.scaleImageQuadToOriginal(corners, scale);
      TrapezoidSelectionView.clampImageQuadToBounds(corners, w, h);
      if (!TrapezoidSelectionView.isValidImageQuad(corners, w, h)) {
        Log.w(TAG, "Detected quad is invalid or degenerate");
        return null;
      }
      if (BuildConfig.FEATURE_CORNER_REFINEMENT) {
        corners = EdgeSnapCornerRefiner.refine(full, corners);
      }
      return corners;
    } catch (Throwable t) {
      Log.w(TAG, "detection failed", t);
      return null;
    }
  }
}
