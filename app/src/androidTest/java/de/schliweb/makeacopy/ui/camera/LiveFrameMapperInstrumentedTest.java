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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import androidx.camera.core.ImageInfo;
import androidx.camera.core.ImageProxy;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import de.schliweb.makeacopy.utils.geom.Point;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The frame conversion and coordinate mapping of the live corner preview, on fake frames. */
@RunWith(AndroidJUnit4.class)
public class LiveFrameMapperInstrumentedTest {

  private static final float EPS = 0.001f;

  // ---- mapToOverlayPoints ----

  @Test
  public void narrowFrameIsCenteredHorizontally() {
    // 200x400 in 800x800: scale 2, content 400x800, 200 left on each side
    assertMapped(
        quad(0, 0, 200, 400), 800, 800, 200, 400, null, new float[] {200, 0, 600, 800});
  }

  @Test
  public void wideFrameIsCenteredVertically() {
    assertMapped(
        quad(0, 0, 400, 200), 800, 800, 400, 200, null, new float[] {0, 200, 800, 600});
  }

  @Test
  public void cropRegionIsWhatFillsTheView() {
    // Region 200x400 starting at (100, 50)
    assertMapped(
        quad(100, 50, 300, 450),
        800,
        800,
        400,
        500,
        new RectF(100, 50, 300, 450),
        new float[] {200, 0, 600, 800});
  }

  @Test
  public void emptyCropRegionIsIgnored() {
    assertMapped(
        quad(0, 0, 200, 400),
        800,
        800,
        200,
        400,
        new RectF(50, 50, 50, 300),
        new float[] {200, 0, 600, 800});
  }

  @Test
  public void unmeasuredViewOrFrameGivesNothing() {
    Point[] src = quad(0, 0, 10, 10);
    assertNull(LiveFrameMapper.mapToOverlayPoints(src, 0, 800, 200, 400, null));
    assertNull(LiveFrameMapper.mapToOverlayPoints(src, 800, 0, 200, 400, null));
    assertNull(LiveFrameMapper.mapToOverlayPoints(src, 800, 800, 0, 400, null));
    assertNull(LiveFrameMapper.mapToOverlayPoints(src, 800, 800, 200, 0, null));
  }

  // ---- computeUprightCropRect: a 640x480 frame analysed at half size ----

  @Test
  public void fullBufferCropNeedsNoRegion() {
    assertNull(cropRect(new Rect(0, 0, 640, 480), 0, 320, 240));
  }

  // The crop (40, 20, 560, 400) is (20, 10, 280, 200) in the 320x240 frame

  @Test
  public void cropWithoutRotationIsOnlyScaled() {
    assertEquals(new RectF(20, 10, 280, 200), cropRect(asymmetricCrop(), 0, 320, 240));
  }

  @Test
  public void cropTurnedByAQuarter() {
    // Upright 240x320: x' = 240 - y, y' = x
    assertEquals(new RectF(40, 20, 230, 280), cropRect(asymmetricCrop(), 90, 240, 320));
  }

  @Test
  public void cropTurnedByAHalf() {
    // x' = 320 - x, y' = 240 - y
    assertEquals(new RectF(40, 40, 300, 230), cropRect(asymmetricCrop(), 180, 320, 240));
  }

  @Test
  public void cropTurnedByThreeQuarters() {
    // Upright 240x320: x' = y, y' = 320 - x
    RectF expected = new RectF(10, 40, 200, 300);
    assertEquals(expected, cropRect(asymmetricCrop(), 270, 240, 320));
    assertEquals(expected, cropRect(asymmetricCrop(), -90, 240, 320));
  }

  @Test
  public void cropIsClampedToTheBitmap() {
    assertEquals(new RectF(0, 10, 320, 200), cropRect(new Rect(-40, 20, 700, 400), 0, 320, 240));
  }

  @Test
  public void cropOutsideTheFrameGivesNothing() {
    assertNull(cropRect(new Rect(700, 20, 800, 400), 0, 320, 240));
    assertNull(cropRect(new Rect(0, 0, 0, 0), 0, 320, 240));
  }

  // ---- yuvToBitmapUprightSmall: an 8x4 frame, white in its top left 2x2 block ----

  @Test
  public void frameIsTurnedClockwiseByItsRotation() {
    assertWhiteCorner(0, 8, 4, false, false);
    assertWhiteCorner(90, 4, 8, true, false);
    assertWhiteCorner(180, 8, 4, true, true);
    assertWhiteCorner(270, 4, 8, false, true);
  }

  @Test
  public void planeLayoutDoesNotChangeTheBitmap() {
    Bitmap packed = convert(frame(8, 1, 4, 1, 0));
    Bitmap padded = convert(frame(12, 1, 12, 2, 0));
    Bitmap spreadLuma = convert(frame(20, 2, 8, 2, 0));

    assertNotNull(packed);
    assertTrue("padded rows, interleaved chroma", packed.sameAs(padded));
    assertTrue("spread luma", packed.sameAs(spreadLuma));
    // The top right is grey tinted by V = 200 and U = 90: red, not blue
    int tinted = packed.getPixel(7, 0);
    assertTrue(Integer.toHexString(tinted), Color.red(tinted) > Color.blue(tinted) + 100);
  }

  @Test
  public void unusablePlanesGiveNoBitmap() {
    ImageInfo info = fake(ImageInfo.class, Map.of("getRotationDegrees", 0));
    assertNull(convert(image(8, 4, info, new ImageProxy.PlaneProxy[0])));
    ImageProxy.PlaneProxy tooShort = plane(new byte[3], 8, 1);
    assertNull(
        convert(image(8, 4, info, new ImageProxy.PlaneProxy[] {tooShort, tooShort, tooShort})));
  }

  // ---- helpers ----

  private static Point[] quad(int left, int top, int right, int bottom) {
    return new Point[] {
      new Point(left, top), new Point(right, top), new Point(right, bottom), new Point(left, bottom)
    };
  }

  /** {@code expected} is left, top, right, bottom of the mapped rectangle. */
  private static void assertMapped(
      Point[] src, int vw, int vh, int bmpW, int bmpH, RectF crop, float[] expected) {
    PointF[] out = LiveFrameMapper.mapToOverlayPoints(src, vw, vh, bmpW, bmpH, crop);
    assertNotNull(out);
    assertEquals(4, out.length);
    float[][] corners = {
      {expected[0], expected[1]},
      {expected[2], expected[1]},
      {expected[2], expected[3]},
      {expected[0], expected[3]}
    };
    for (int i = 0; i < 4; i++) {
      assertEquals("x of corner " + i, corners[i][0], out[i].x, EPS);
      assertEquals("y of corner " + i, corners[i][1], out[i].y, EPS);
    }
  }

  private static Rect asymmetricCrop() {
    return new Rect(40, 20, 560, 400);
  }

  private static RectF cropRect(Rect crop, int rotation, int bmpW, int bmpH) {
    ImageProxy image =
        fake(
            ImageProxy.class,
            Map.of(
                "getCropRect",
                crop,
                "getWidth",
                640,
                "getHeight",
                480,
                "getImageInfo",
                fake(ImageInfo.class, Map.of("getRotationDegrees", rotation))));
    return LiveFrameMapper.computeUprightCropRect(image, 320, bmpW, bmpH);
  }

  private static void assertWhiteCorner(
      int rotation, int width, int height, boolean right, boolean bottom) {
    Bitmap bmp = convert(frame(8, 1, 4, 1, rotation));
    assertNotNull(bmp);
    assertEquals("width at " + rotation, width, bmp.getWidth());
    assertEquals("height at " + rotation, height, bmp.getHeight());
    for (boolean r : new boolean[] {false, true}) {
      for (boolean b : new boolean[] {false, true}) {
        int pixel = bmp.getPixel(r ? width - 1 : 0, b ? height - 1 : 0);
        boolean white = Color.red(pixel) > 200 && Color.green(pixel) > 200;
        assertEquals(
            "corner right=" + r + " bottom=" + b + " at " + rotation,
            r == right && b == bottom,
            white);
      }
    }
  }

  private static Bitmap convert(ImageProxy image) {
    return LiveFrameMapper.yuvToBitmapUprightSmall(image, 8);
  }

  /**
   * The test frame in the given plane layout: white top left block, black left half, grey tinted
   * right half. What lies between the samples is filled with a value that would show.
   */
  private static ImageProxy frame(
      int yRowStride, int yPixelStride, int uvRowStride, int uvPixelStride, int rotation) {
    byte[] y = new byte[yRowStride * 4];
    byte[] u = new byte[uvRowStride * 2];
    byte[] v = new byte[uvRowStride * 2];
    Arrays.fill(y, (byte) 255);
    Arrays.fill(u, (byte) 255);
    Arrays.fill(v, (byte) 0);
    for (int row = 0; row < 4; row++) {
      for (int col = 0; col < 8; col++) {
        int luma = col >= 4 ? 128 : row < 2 && col < 2 ? 235 : 16;
        y[row * yRowStride + col * yPixelStride] = (byte) luma;
      }
    }
    for (int row = 0; row < 2; row++) {
      for (int col = 0; col < 4; col++) {
        int at = row * uvRowStride + col * uvPixelStride;
        u[at] = (byte) (col < 2 ? 128 : 90);
        v[at] = (byte) (col < 2 ? 128 : 200);
      }
    }
    return image(
        8,
        4,
        fake(ImageInfo.class, Map.of("getRotationDegrees", rotation)),
        new ImageProxy.PlaneProxy[] {
          plane(y, yRowStride, yPixelStride),
          plane(u, uvRowStride, uvPixelStride),
          plane(v, uvRowStride, uvPixelStride)
        });
  }

  private static ImageProxy image(
      int width, int height, ImageInfo info, ImageProxy.PlaneProxy[] planes) {
    return fake(
        ImageProxy.class,
        Map.of("getWidth", width, "getHeight", height, "getImageInfo", info, "getPlanes", planes));
  }

  private static ImageProxy.PlaneProxy plane(byte[] data, int rowStride, int pixelStride) {
    return fake(
        ImageProxy.PlaneProxy.class,
        Map.of(
            "getBuffer",
            ByteBuffer.wrap(data),
            "getRowStride",
            rowStride,
            "getPixelStride",
            pixelStride));
  }

  /** An implementation of the interface that answers only the given getters. */
  private static <T> T fake(Class<T> type, Map<String, Object> values) {
    return type.cast(
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, args) -> {
              Object value = values.get(method.getName());
              if (value == null) throw new UnsupportedOperationException(method.getName());
              return value;
            }));
  }
}
