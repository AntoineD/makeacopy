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

import static org.junit.Assert.assertEquals;

import java.text.DecimalFormatSymbols;
import org.junit.Test;

public class SavedCameraZoomTest {

  @Test
  public void formatsAsTheCameraScreen() {
    char sep = DecimalFormatSymbols.getInstance().getDecimalSeparator();
    assertEquals("1", SavedCameraZoom.format(1f));
    assertEquals("2", SavedCameraZoom.format(2f));
    assertEquals("1" + sep + "5", SavedCameraZoom.format(1.5f));
    assertEquals("12", SavedCameraZoom.format(12.3f));
  }
}
