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
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BatchScanSettingsZoomTest {

  @Test
  public void roundingIsTheSameZoom() {
    assertTrue(BatchScanSettings.isSameZoom(1f, 1f));
    assertTrue(BatchScanSettings.isSameZoom(2f, 1.9999f));
    assertTrue(BatchScanSettings.isSameZoom(4.98f, 5f));
  }

  @Test
  public void anotherZoomIsNot() {
    assertFalse(BatchScanSettings.isSameZoom(1f, 2f));
    assertFalse(BatchScanSettings.isSameZoom(2f, 1f));
    assertFalse(BatchScanSettings.isSameZoom(1f, 1.1f));
  }
}
