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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.schliweb.makeacopy.ml.corners.DetectionResult;
import de.schliweb.makeacopy.ml.corners.Source;
import org.junit.Test;

public class BatchCornerDetectorTest {

  private static DetectionResult withConfidence(Double confidence) {
    return DetectionResult.success(Source.DOCQUAD, new double[4][2]).withConfidence(confidence);
  }

  @Test
  public void zeroConfidenceIsUnsure() {
    assertTrue(BatchCornerDetector.isUnsure(withConfidence(0.0)));
  }

  @Test
  public void lowConfidenceIsUnsure() {
    assertTrue(BatchCornerDetector.isUnsure(withConfidence(0.05)));
  }

  @Test
  public void thresholdConfidenceIsNotUnsure() {
    assertFalse(BatchCornerDetector.isUnsure(withConfidence(0.1)));
  }

  @Test
  public void highConfidenceIsNotUnsure() {
    assertFalse(BatchCornerDetector.isUnsure(withConfidence(0.9)));
  }

  @Test
  public void unknownConfidenceIsNotUnsure() {
    assertFalse(BatchCornerDetector.isUnsure(withConfidence(null)));
  }

  @Test
  public void nothingFoundIsNotAFailure() throws Exception {
    assertNull(BatchCornerDetector.nothing(DetectionResult.fail(Source.DOCQUAD)));
    assertNull(BatchCornerDetector.nothing(withConfidence(0.0)));
  }

  @Test
  public void failedRunIsAFailureAlsoWithAWeakResult() {
    DetectionResult weak = withConfidence(0.0).asError();
    assertTrue(weak.success);
    assertTrue(BatchCornerDetector.isUnsure(weak));
    for (DetectionResult r : new DetectionResult[] {weak, DetectionResult.error(Source.DOCQUAD)}) {
      assertThrows(
          BatchCornerDetector.DetectionFailedException.class,
          () -> BatchCornerDetector.nothing(r));
    }
  }
}
