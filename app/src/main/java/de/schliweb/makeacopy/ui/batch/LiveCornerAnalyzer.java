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
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.view.PreviewView;
import de.schliweb.makeacopy.ml.corners.CornerDetector;
import de.schliweb.makeacopy.ml.corners.CornerDetectorFactory;
import de.schliweb.makeacopy.ml.corners.DetectionResult;
import de.schliweb.makeacopy.ml.corners.LiveDetections;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.camera.CameraCornersOverlay;
import de.schliweb.makeacopy.ui.camera.LiveFrameMapper;
import de.schliweb.makeacopy.ui.crop.TrapezoidSelectionView;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.image.ImageOps;
import de.schliweb.makeacopy.utils.image.raster.Nv21;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live document detection for the batch scan screen (mirrors CameraFragment's analysis). Detection,
 * smoothing and the valid/invalid counters live on the analyzer thread only; the main thread merely
 * receives an immutable {@link Snapshot} to render. {@link #pause()}, {@link #resume()} and {@link
 * #release()} are main-thread calls that only touch volatile flags.
 *
 * <p>DocQuadRunner is also used by the batch pipeline on its executor thread. NcnnNet.run takes a
 * read lock and every native run has its own extractor, so concurrent runs are supported; no extra
 * serialization is needed.
 */
final class LiveCornerAnalyzer {
  private static final String TAG = "LiveCornerAnalyzer";

  /** What the main thread renders: the smoothed corners and the show/hide decision. */
  private static final class Snapshot {
    // Null if this frame has no detection. A private copy, never touched again by the analyzer
    @Nullable final PointF[] corners;
    final boolean showReady; // enough consecutive valid frames to appear
    final boolean hide; // enough consecutive invalid frames to disappear

    Snapshot(@Nullable PointF[] corners, boolean showReady, boolean hide) {
      this.corners = corners;
      this.showReady = showReady;
      this.hide = hide;
    }
  }

  private final Context appCtx;
  private final DocQuadRunner docQuadRunner;
  private final PreviewView previewView;
  private final CameraCornersOverlay overlay;
  private final Handler main;
  private final ExecutorService executor;

  @Nullable private ImageAnalysis imageAnalysis; // main thread
  private volatile boolean paused;
  private volatile boolean released;
  // Main -> analyzer: smoothing state is stale (pause/resume); the analyzer resets it itself.
  private volatile boolean resetRequested;

  // Analyzer-thread state only.
  @Nullable private CornerDetector liveDetector;
  private long lastAnalysisTs;
  private long lastConversionMs; // of the last frame, to foresee when detection would be asked for
  private int consecutiveValidFrames;
  private int consecutiveInvalidFrames;
  @Nullable private PointF[] lastFilteredCorners;

  LiveCornerAnalyzer(
      @NonNull Context appCtx,
      @NonNull DocQuadRunner docQuadRunner,
      @NonNull PreviewView previewView,
      @NonNull CameraCornersOverlay overlay,
      @NonNull Handler main) {
    this.appCtx = appCtx;
    this.docQuadRunner = docQuadRunner;
    this.previewView = previewView;
    this.overlay = overlay;
    this.main = main;
    this.executor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t =
                  new Thread(
                      () -> {
                        // Yield to the page pipeline.
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                        r.run();
                      },
                      "BatchCornerAnalysis");
              t.setDaemon(true);
              return t;
            });
  }

  /** Main thread: starts analysing frames of the given (already bound) use case. */
  void attach(@NonNull ImageAnalysis analysis) {
    imageAnalysis = analysis;
    if (!paused && !released) analysis.setAnalyzer(executor, this::analyzeFrame);
  }

  /** Main thread: stops analysis (capture, detection preview) and clears the overlay. */
  void pause() {
    paused = true;
    resetRequested = true;
    if (imageAnalysis != null) imageAnalysis.clearAnalyzer();
    overlay.setCorners(null);
  }

  /** Main thread: resumes analysis; no-op if not paused or released. */
  void resume() {
    if (!paused || released) return;
    resetRequested = true;
    paused = false;
    if (imageAnalysis != null) imageAnalysis.setAnalyzer(executor, this::analyzeFrame);
  }

  /** Main thread: stops for good (view destroyed). */
  void release() {
    released = true;
    if (imageAnalysis != null) imageAnalysis.clearAnalyzer();
    imageAnalysis = null;
    executor.shutdownNow();
  }

  /** Analyzer thread. */
  private void analyzeFrame(@NonNull ImageProxy image) {
    Bitmap bmp = null;
    try {
      if (paused || released) return;
      if (resetRequested) {
        resetRequested = false;
        consecutiveValidFrames = 0;
        consecutiveInvalidFrames = 0;
        lastFilteredCorners = null;
      }
      long now = System.currentTimeMillis();
      if (now - lastAnalysisTs < LiveFrameMapper.LIVE_ANALYSIS_INTERVAL_MS) return;
      lastAnalysisTs = now;

      // Between two inferences the detector repeats its result: no need to convert the frame
      DetectionResult result =
          liveDetector != null ? LiveDetections.fresh(liveDetector, lastConversionMs) : null;
      final int bmpW;
      final int bmpH;
      if (result != null) {
        int[] size =
            Nv21.uprightSize(
                image.getWidth(),
                image.getHeight(),
                image.getImageInfo().getRotationDegrees(),
                ImageOps.DETECTION_MAX_EDGE);
        bmpW = size[0];
        bmpH = size[1];
      } else {
        long start = SystemClock.uptimeMillis();
        bmp = LiveFrameMapper.yuvToBitmapUprightSmall(image, ImageOps.DETECTION_MAX_EDGE);
        if (bmp == null) return;
        lastConversionMs = SystemClock.uptimeMillis() - start;
        bmpW = bmp.getWidth();
        bmpH = bmp.getHeight();
        result = detectLiveCorners(bmp);
      }

      Point[] pts =
          result != null && result.success
              ? TrapezoidSelectionView.pointsFromDetectionResult(result)
              : null;
      RectF crop =
          LiveFrameMapper.computeUprightCropRect(image, ImageOps.DETECTION_MAX_EDGE, bmpW, bmpH);
      PointF[] viewPts =
          pts != null
              ? LiveFrameMapper.mapToOverlayPoints(
                  pts, previewView.getWidth(), previewView.getHeight(), bmpW, bmpH, crop)
              : null;
      smoothOverlayCorners(viewPts);
      boolean hide = consecutiveInvalidFrames >= LiveFrameMapper.OVERLAY_HIDE_AFTER_INVALID;
      PointF[] shown =
          viewPts == null || lastFilteredCorners == null ? null : copy(lastFilteredCorners);
      if (hide) lastFilteredCorners = null; // reset here, on the analyzer thread
      final Snapshot snapshot =
          new Snapshot(
              shown, consecutiveValidFrames >= LiveFrameMapper.OVERLAY_SHOW_AFTER_VALID, hide);
      main.post(() -> render(snapshot));
    } catch (Exception e) {
      Log.w(TAG, "analyzeFrame failed: " + e.getMessage(), e);
    } finally {
      if (bmp != null && !bmp.isRecycled()) bmp.recycle();
      image.close();
    }
  }

  @Nullable
  private DetectionResult detectLiveCorners(Bitmap bmp) {
    CornerDetector detector = liveDetector;
    if (detector == null) {
      detector = CornerDetectorFactory.forLive(appCtx, docQuadRunner);
      liveDetector = detector;
    }
    return detector.detect(bmp, appCtx);
  }

  private static PointF[] copy(PointF[] src) {
    PointF[] out = new PointF[src.length];
    for (int i = 0; i < src.length; i++) out[i] = new PointF(src[i].x, src[i].y);
    return out;
  }

  /** Analyzer thread: as CameraFragment#smoothOverlayCorners (valid/invalid counting + EMA). */
  private void smoothOverlayCorners(@Nullable PointF[] viewPts) {
    if (viewPts == null) {
      consecutiveInvalidFrames++;
      consecutiveValidFrames = 0;
      return;
    }
    consecutiveValidFrames++;
    consecutiveInvalidFrames = 0;
    if (lastFilteredCorners == null) {
      lastFilteredCorners = copy(viewPts);
      return;
    }
    float a = LiveFrameMapper.CORNER_EMA_ALPHA;
    for (int i = 0; i < 4; i++) {
      PointF f = lastFilteredCorners[i];
      f.x = a * viewPts[i].x + (1f - a) * f.x;
      f.y = a * viewPts[i].y + (1f - a) * f.y;
    }
  }

  /** Main thread: as CameraFragment#renderCornerOverlay (show/hide hysteresis). */
  private void render(@NonNull Snapshot s) {
    if (paused || released) return;
    boolean shouldShow = s.showReady || overlay.getVisibility() == View.VISIBLE;
    if (s.corners != null && shouldShow) {
      overlay.setCorners(s.corners);
    } else if (s.hide) {
      overlay.setCorners(null);
    }
  }
}
