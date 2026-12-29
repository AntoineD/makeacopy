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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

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
    settings.setFixedCornersFromPixels(quad(100, 200, 900, 220, 880, 1400, 120, 1380), 1000, 1600, 1f);
    assertQuad(
        quad(200, 100, 1800, 110, 1760, 700, 240, 690),
        BatchScanSettings.denormalize(
            new BatchScanSettings(context).getFixedCorners(), 2000, 800));
  }

  @Test
  public void unsetOrMalformedFixedCornersAreNull() {
    assertNull(settings.getFixedCorners());
    for (String bad :
        new String[] {"", "0,0,1,0,1,1,0", "0,0,1,0,1,1,0,1,0", "0,0,1,0,1,x,0,1"}) {
      store("fixed_corners", bad);
      assertNull(bad, settings.getFixedCorners());
    }
  }

  @Test
  public void defaults() {
    assertEquals(BatchScanSettings.CropMode.AUTO, settings.getCropMode());
    assertEquals(BatchScanSettings.JpegMultiPage.NUMBERED, settings.getJpegMultiPage());
    assertNull(settings.getFixedCorners());
    assertEquals(1f, settings.getFixedZoom(), 0f);
  }

  @Test
  public void fixedModeWithoutFramingReadsAsAuto() {
    settings.setCropMode(BatchScanSettings.CropMode.FIXED);
    assertEquals(BatchScanSettings.CropMode.AUTO, settings.getCropMode());
    assertEquals(BatchScanSettings.CropMode.AUTO, settings.currentCropSpec().mode());

    // The stored mode is kept: it applies as soon as there is a framing
    settings.setFixedCornersFromPixels(quad(0, 0, 10, 0, 10, 10, 0, 10), 10, 10, 1f);
    assertEquals(BatchScanSettings.CropMode.FIXED, settings.getCropMode());
    assertEquals(BatchScanSettings.CropMode.FIXED, settings.currentCropSpec().mode());
  }

  @Test
  public void unknownEnumValuesFallBackToDefaults() {
    store("crop_mode", "MAGIC");
    store("jpeg_multipage", "TIFF");
    assertEquals(BatchScanSettings.CropMode.AUTO, settings.getCropMode());
    assertEquals(BatchScanSettings.JpegMultiPage.NUMBERED, settings.getJpegMultiPage());
  }

  @Test
  public void fixedZoomIsStoredWithTheCorners() {
    settings.setFixedCornersFromPixels(quad(0, 0, 10, 0, 10, 10, 0, 10), 10, 10, 2.5f);
    assertEquals(2.5f, new BatchScanSettings(context).getFixedZoom(), 0f);
    settings.setFixedCornersFromPixels(quad(0, 0, 10, 0, 10, 10, 0, 10), 10, 10, 1f);
    assertEquals(1f, settings.getFixedZoom(), 0f);
  }

  @Test
  public void framingStoredBeforeTheZoomWasAt1x() {
    store("fixed_corners", "0,0,1,0,1,1,0,1");
    assertNotNull(settings.getFixedCorners());
    assertEquals(1f, settings.getFixedZoom(), 0f);
  }

  @Test
  public void formerPdfMultiPageValueFallsBackToNumbered() {
    store("jpeg_multipage", "PDF");
    assertEquals(BatchScanSettings.JpegMultiPage.NUMBERED, settings.getJpegMultiPage());
  }

  @Test
  public void settersRoundTrip() {
    BatchScanSettings other = new BatchScanSettings(context);
    // Without a framing FIXED reads as AUTO
    settings.setFixedCornersFromPixels(quad(0, 0, 10, 0, 10, 10, 0, 10), 10, 10, 1f);
    for (BatchScanSettings.CropMode mode : BatchScanSettings.CropMode.values()) {
      settings.setCropMode(mode);
      assertEquals(mode, other.getCropMode());
    }
    for (BatchScanSettings.JpegMultiPage mode : BatchScanSettings.JpegMultiPage.values()) {
      settings.setJpegMultiPage(mode);
      assertEquals(mode, other.getJpegMultiPage());
    }
  }
}
