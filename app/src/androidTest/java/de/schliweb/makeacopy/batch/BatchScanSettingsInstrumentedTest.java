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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.utils.geom.Point;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class BatchScanSettingsInstrumentedTest {

  private static final double EPS = 1e-9;

  private Context context;
  private PrefsSnapshot prefs;
  private BatchScanSettings settings;

  @Before
  public void setUp() {
    context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    prefs = PrefsSnapshot.takeAndClear(context, SettingsCatalog.PREFS_VOICE_BATCH);
    settings = new BatchScanSettings(context);
  }

  @After
  public void tearDown() {
    prefs.restore();
  }

  private static Point[] quad(double... xy) {
    Point[] p = new Point[4];
    for (int i = 0; i < 4; i++) p[i] = new Point(xy[2 * i], xy[2 * i + 1]);
    return p;
  }

  private static void assertQuad(Point[] expected, Point[] actual) {
    assertEquals(4, actual.length);
    for (int i = 0; i < 4; i++) {
      assertEquals("x of corner " + i, expected[i].x, actual[i].x, 1e-6);
      assertEquals("y of corner " + i, expected[i].y, actual[i].y, 1e-6);
    }
  }

  private void store(String key, String value) {
    context
        .getSharedPreferences(SettingsCatalog.PREFS_VOICE_BATCH, Context.MODE_PRIVATE)
        .edit()
        .putString(key, value)
        .commit();
  }

  @Test
  public void normalizeDenormalizeRoundTripKeepsCornerOrder() {
    Point[] corners = quad(40, 100, 360, 120, 380, 950, 20, 900);
    double[][] n = BatchScanSettings.normalize(corners, 400, 1000);
    double[][] expected = {{0.1, 0.1}, {0.9, 0.12}, {0.95, 0.95}, {0.05, 0.9}};
    for (int i = 0; i < 4; i++) {
      assertEquals(expected[i][0], n[i][0], EPS);
      assertEquals(expected[i][1], n[i][1], EPS);
    }
    assertQuad(corners, BatchScanSettings.denormalize(n, 400, 1000));
  }

  @Test
  public void normalizeClampsOutOfBoundsCorners() {
    double[][] n =
        BatchScanSettings.normalize(quad(-20, -5, 500, 0, 400, 1200, -1, 1000), 400, 1000);
    assertQuad(quad(0, 0, 400, 0, 400, 1000, 0, 1000), BatchScanSettings.denormalize(n, 400, 1000));
  }

  @Test
  public void fixedCornersScaleToAnotherResolution() {
    settings.setFixedCornersFromPixels(quad(100, 200, 900, 220, 880, 1400, 120, 1380), 1000, 1600);
    assertQuad(
        quad(200, 100, 1800, 110, 1760, 700, 240, 690),
        new BatchScanSettings(context).getFixedCornersPixels(2000, 800));
  }

  @Test
  public void unsetOrMalformedFixedCornersAreNull() {
    assertNull(settings.getFixedCorners());
    assertNull(settings.getFixedCornersPixels(100, 100));
    for (String bad :
        new String[] {"", "0,0,1,0,1,1,0", "0,0,1,0,1,1,0,1,0", "0,0,1,0,1,x,0,1"}) {
      store("fixed_corners", bad);
      assertNull(bad, settings.getFixedCorners());
      assertNull(bad, settings.getFixedCornersPixels(100, 100));
    }
  }

  @Test
  public void defaults() {
    assertEquals(BatchScanSettings.CropMode.AUTO, settings.getCropMode());
    assertFalse(settings.isOcrEnabled());
    assertFalse(settings.isJpeg());
    assertEquals(BatchScanSettings.JpegMultiPage.NUMBERED, settings.getJpegMultiPage());
    assertNull(settings.getFixedCorners());
  }

  @Test
  public void unknownEnumValuesFallBackToDefaults() {
    store("crop_mode", "MAGIC");
    store("jpeg_multipage", "TIFF");
    assertEquals(BatchScanSettings.CropMode.AUTO, settings.getCropMode());
    assertEquals(BatchScanSettings.JpegMultiPage.NUMBERED, settings.getJpegMultiPage());
  }

  @Test
  public void settersRoundTrip() {
    BatchScanSettings other = new BatchScanSettings(context);
    for (BatchScanSettings.CropMode mode : BatchScanSettings.CropMode.values()) {
      settings.setCropMode(mode);
      assertEquals(mode, other.getCropMode());
    }
    for (BatchScanSettings.JpegMultiPage mode : BatchScanSettings.JpegMultiPage.values()) {
      settings.setJpegMultiPage(mode);
      assertEquals(mode, other.getJpegMultiPage());
    }
    for (boolean value : new boolean[] {true, false}) {
      settings.setOcrEnabled(value);
      assertEquals(value, other.isOcrEnabled());
      settings.setJpeg(value);
      assertEquals(value, other.isJpeg());
    }
    settings.setOcrEnabled(true);
    assertTrue(other.isOcrEnabled());
    assertFalse("the two switches are independent", other.isJpeg());
  }
}
