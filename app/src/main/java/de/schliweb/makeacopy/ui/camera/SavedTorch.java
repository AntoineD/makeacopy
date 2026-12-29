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

import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.ViewModelProvider;

/**
 * The flashlight switched on at the camera screen, for other screens that bind the camera. Mirrors
 * {@code CameraFragment} ({@code restoreTorchForNewScreen}, {@code onCameraOpened}); changes there
 * must be mirrored here. The wish itself is only changed on the camera screen, see {@link
 * TorchWish}.
 */
public final class SavedTorch {

  private SavedTorch() {}

  /**
   * Switches the lamp on if the user wants it; to be repeated whenever the camera is opened again
   * (closing it puts the lamp out), and after each page so that the wish does not expire meanwhile.
   */
  public static void apply(@NonNull FragmentActivity activity, @NonNull Camera camera) {
    TorchWish wish = new ViewModelProvider(activity).get(CameraViewModel.class).getTorchWish();
    if (!wish.onCameraReopened(SystemClock.elapsedRealtime())) return;
    if (camera.getCameraInfo().hasFlashUnit()) camera.getCameraControl().enableTorch(true);
  }
}
