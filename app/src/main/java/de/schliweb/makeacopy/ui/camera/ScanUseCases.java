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

import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.Preview;
import androidx.camera.core.ViewPort;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.view.PreviewView;

/**
 * The use cases of the camera screen, for other screens that bind the camera. Mirrors {@code
 * CameraFragment#bindWithTier} (PERF tier) and {@code buildSharedViewPort}; keep in sync.
 */
public final class ScanUseCases {

  private static final String TAG = "ScanUseCases";

  private ScanUseCases() {}

  public static boolean isSony() {
    return "sony".equalsIgnoreCase(Build.MANUFACTURER);
  }

  // Same emulator check as CameraFragment#bindWithTier.
  private static boolean isEmulator() {
    return Build.HARDWARE.contains("goldfish")
        || Build.HARDWARE.contains("ranchu")
        || Build.PRODUCT.contains("sdk")
        || Build.MODEL.contains("Emulator")
        || Build.MODEL.contains("Android SDK built for");
  }

  private static ResolutionSelector.Builder ratio43Selector() {
    return new ResolutionSelector.Builder()
        .setAspectRatioStrategy(
            new AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO));
  }

  /** Same Preview configuration as CameraFragment#bindWithTier (PERF tier). */
  @OptIn(markerClass = ExperimentalCamera2Interop.class)
  public static Preview buildPreview(int rotation) {
    Preview.Builder builder =
        new Preview.Builder()
            .setResolutionSelector(ratio43Selector().build())
            .setTargetRotation(rotation);
    if (!isSony() && !isEmulator()) {
      new Camera2Interop.Extender<>(builder)
          .setCaptureRequestOption(
              android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
              new android.util.Range<>(15, 30));
    }
    return builder.build();
  }

  /** Same ImageCapture configuration as CameraFragment#bindWithTier (PERF tier). */
  @OptIn(markerClass = ExperimentalCamera2Interop.class)
  public static ImageCapture buildImageCapture(int rotation) {
    ResolutionSelector.Builder rs =
        ratio43Selector()
            .setResolutionStrategy(
                new ResolutionStrategy(
                    new android.util.Size(4032, 3024),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER));
    ImageCapture.Builder builder =
        new ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(rs.build())
            .setTargetRotation(rotation)
            .setJpegQuality(98);
    if (!isSony() && !isEmulator()) {
      Camera2Interop.Extender<ImageCapture> ext = new Camera2Interop.Extender<>(builder);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
          new android.util.Range<>(15, 30));
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE,
          android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.EDGE_MODE,
          android.hardware.camera2.CaptureRequest.EDGE_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
          android.hardware.camera2.CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.SHADING_MODE,
          android.hardware.camera2.CaptureRequest.SHADING_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.CONTROL_ENABLE_ZSL, false);
    }
    return builder.build();
  }

  /** Live-analysis use case: 4:3, 1280x960 YUV, latest frame only (as CameraFragment). */
  public static ImageAnalysis buildImageAnalysis(int rotation) {
    ResolutionSelector rs =
        ratio43Selector()
            .setResolutionStrategy(
                new ResolutionStrategy(
                    new android.util.Size(1280, 960),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build();
    return new ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .setTargetRotation(rotation)
        .setResolutionSelector(rs)
        .build();
  }

  /** As CameraFragment#buildSharedViewPort. */
  public static ViewPort buildSharedViewPort(
      @Nullable PreviewView previewView, @NonNull Resources resources, int rotation) {
    try {
      if (previewView != null && previewView.getWidth() > 0 && previewView.getHeight() > 0) {
        ViewPort vp = previewView.getViewPort(rotation);
        if (vp != null) return vp;
      }
    } catch (RuntimeException e) {
      Log.w(TAG, "PreviewView.getViewPort failed, using 4:3 fallback", e);
    }
    boolean portrait =
        resources.getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
    android.util.Rational ratio =
        portrait ? new android.util.Rational(3, 4) : new android.util.Rational(4, 3);
    return new ViewPort.Builder(ratio, rotation).setScaleType(ViewPort.FIT).build();
  }
}
