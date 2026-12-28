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

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ZoomState;
import androidx.camera.lifecycle.ProcessCameraProvider;
import java.text.DecimalFormat;

/**
 * The zoom chosen on the camera screen, for other screens that bind the camera. Mirrors {@code
 * CameraFragment} ({@code readPersistedZoomRatio}, {@code desiredLensForZoom}, {@code
 * buildCameraSelectorForZoom}, {@code applySelectedZoomRatio}, {@code formatZoomRatio}); changes
 * there must be mirrored here. It never writes the preference. One instance per camera binding:
 * {@link #selector} first, then {@link #apply}.
 */
public final class SavedCameraZoom {

  private static final String PREFS = "export_options";
  private static final String PREF_CAMERA_ZOOM_RATIO = "camera_zoom_ratio";

  private final float requested;

  /** Zoom factor of the bound lens relative to the default back camera. */
  private float lensFactor = 1.0f;

  private SavedCameraZoom(float requested) {
    this.requested = requested;
  }

  @NonNull
  public static SavedCameraZoom read(@NonNull Context ctx) {
    return new SavedCameraZoom(
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat(PREF_CAMERA_ZOOM_RATIO, CameraZoomOptions.DEFAULT_ZOOM_RATIO));
  }

  /** The default back camera, or the dedicated lens for the saved ratio. */
  @NonNull
  public CameraSelector selector(@NonNull ProcessCameraProvider provider) {
    CameraLensSelector.LensInfo lens =
        CameraLensSelector.chooseLens(CameraLensSelector.resolveBackLenses(provider), requested);
    if (lens == null) {
      lensFactor = 1.0f;
      return CameraSelector.DEFAULT_BACK_CAMERA;
    }
    lensFactor = lens.zoomFactor;
    return CameraLensSelector.buildSelector(lens.cameraId);
  }

  /**
   * Applies the part of the saved ratio the bound lens does not cover; to be repeated whenever the
   * camera is opened again (CameraX resets the zoom to 1x).
   *
   * @return the effective ratio, relative to the default back camera
   */
  public float apply(@NonNull Camera camera) {
    ZoomState state = camera.getCameraInfo().getZoomState().getValue();
    if (state == null) return lensFactor;
    float withinLens =
        CameraZoomOptions.normalize(
            requested / lensFactor, state.getMinZoomRatio(), state.getMaxZoomRatio());
    camera.getCameraControl().setZoomRatio(withinLens);
    return withinLens * lensFactor;
  }

  /** The ratio as shown on the camera screen, e.g. {@code 2} or {@code 1.5} (without "×"). */
  @NonNull
  public static String format(float ratio) {
    DecimalFormat format =
        new DecimalFormat(ratio < 10f && ratio != Math.round(ratio) ? "0.#" : "0");
    return format.format(ratio);
  }
}
