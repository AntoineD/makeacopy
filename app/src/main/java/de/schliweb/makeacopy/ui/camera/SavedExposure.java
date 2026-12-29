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
import android.content.SharedPreferences;
import android.util.Range;
import android.util.Rational;
import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.camera.core.ExposureState;
import de.schliweb.makeacopy.ui.options.OptionsDialogFragment;

/**
 * The exposure compensation chosen on the camera screen, for other screens that bind the camera.
 * Mirrors {@code CameraFragment} ({@code setupExposureCompensation}, {@code
 * applyExposureCompensation}); changes there must be mirrored here. It never writes the preference.
 */
public final class SavedExposure {

  private static final String PREFS = "export_options";

  private SavedExposure() {}

  /**
   * Applies the saved compensation, or none when the option is off; to be repeated whenever the
   * camera is opened again (CameraX drops the compensation when it closes).
   */
  public static void apply(@NonNull Context ctx, @NonNull Camera camera) {
    ExposureState state = camera.getCameraInfo().getExposureState();
    if (!state.isExposureCompensationSupported()) return;
    SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    int index =
        prefs.getBoolean(OptionsDialogFragment.BUNDLE_EXPOSURE_COMPENSATION, false)
            ? prefs.getInt(CameraFragment.PREF_EXPOSURE_INDEX, 0)
            : 0;
    Range<Integer> range = state.getExposureCompensationRange();
    Rational stepRational = state.getExposureCompensationStep();
    float step = stepRational != null ? stepRational.floatValue() : 0f;
    camera
        .getCameraControl()
        .setExposureCompensationIndex(
            ExposureCompensationHelper.clampIndex(
                index,
                ExposureCompensationHelper.clampRangeLower(range.getLower(), step),
                ExposureCompensationHelper.clampRangeUpper(range.getUpper(), step)));
  }
}
