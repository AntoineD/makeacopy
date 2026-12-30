/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ml.corners;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** What a live detector ({@link CornerDetectorFactory#forLive}) tells besides detecting. */
public final class LiveDetections {

  private LiveDetections() {}

  /** The live detector reports "no document" below this DocQuad confidence. */
  public static final double MIN_CONFIDENCE = ThrottledDocQuadLiveDetector.MIN_LIVE_CONFIDENCE;

  /**
   * The detector's cached result, if {@code detect} would still return it {@code aheadMs} from now:
   * the frame then need not be converted. A result without success means "no document"; {@code
   * null} means the detector needs a frame.
   */
  @Nullable
  public static DetectionResult fresh(@NonNull CornerDetector detector, long aheadMs) {
    return detector instanceof ThrottledDocQuadLiveDetector live ? live.freshResult(aheadMs) : null;
  }
}
