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

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.ui.crop.CropAspectRatio;
import de.schliweb.makeacopy.ui.crop.CropPrefsHelper;
import de.schliweb.makeacopy.utils.geom.Point;

/** Settings of the voice batch scan mode (prefs file {@code voice_batch}). */
public final class BatchScanSettings {

  public enum CropMode {
    AUTO,
    FIXED
  }

  /** How a multi-page document is written when the format is JPEG. */
  public enum JpegMultiPage {
    /** One JPEG per page, {@code <base>_001.jpg}, {@code <base>_002.jpg}… */
    NUMBERED,
    /** One ZIP archive with a JPEG per page. */
    ZIP
  }

  /**
   * The aspect ratio chosen on the crop screen.
   *
   * @param original "original" was chosen: the legacy heuristic runs
   * @param ratio short/long side to warp to, or {@code null} to estimate it
   */
  public record Aspect(boolean original, @Nullable Double ratio) {}

  /**
   * The crop settings of one page, as they were when it was captured.
   *
   * @param fixedCorners normalized corners for {@link CropMode#FIXED}, {@code null} if none were
   *     memorized (or in AUTO mode)
   * @param aspect {@code null} if it was not recorded: the one in force when processing applies
   */
  public record CropSpec(
      CropMode mode, @Nullable double[][] fixedCorners, @Nullable Aspect aspect) {
    public CropSpec(CropMode mode, @Nullable double[][] fixedCorners) {
      this(mode, fixedCorners, null);
    }
  }

  private static final String PREFS = SettingsCatalog.PREFS_VOICE_BATCH;
  private static final String KEY_CROP_MODE = "crop_mode";
  private static final String KEY_FIXED_CORNERS = "fixed_corners";
  private static final String KEY_FIXED_ZOOM = "fixed_zoom";
  private static final String KEY_JPEG_MULTIPAGE = "jpeg_multipage";

  /** Zoom ratios closer than this frame the same picture. */
  private static final float ZOOM_TOLERANCE = 0.05f;

  private final Context app;
  private final SharedPreferences prefs;

  public BatchScanSettings(Context ctx) {
    app = ctx.getApplicationContext();
    prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  /** The stored mode; {@link CropMode#AUTO} instead of FIXED while no framing is memorized. */
  public CropMode getCropMode() {
    try {
      CropMode mode = CropMode.valueOf(prefs.getString(KEY_CROP_MODE, CropMode.AUTO.name()));
      return mode == CropMode.FIXED && getFixedCorners() == null ? CropMode.AUTO : mode;
    } catch (IllegalArgumentException e) {
      return CropMode.AUTO;
    }
  }

  public void setCropMode(CropMode mode) {
    prefs.edit().putString(KEY_CROP_MODE, mode.name()).apply();
  }

  /** The crop settings in force now. */
  @NonNull
  public CropSpec currentCropSpec() {
    CropMode mode = getCropMode();
    return new CropSpec(mode, mode == CropMode.FIXED ? getFixedCorners() : null, currentAspect());
  }

  /** The aspect ratio in force on the crop screen. */
  @NonNull
  public Aspect currentAspect() {
    boolean original = CropPrefsHelper.getLastAspect(app) == CropAspectRatio.ORIGINAL;
    return new Aspect(original, original ? null : CropPrefsHelper.resolveActiveRatio(app));
  }

  public JpegMultiPage getJpegMultiPage() {
    try {
      return JpegMultiPage.valueOf(
          prefs.getString(KEY_JPEG_MULTIPAGE, JpegMultiPage.NUMBERED.name()));
    } catch (IllegalArgumentException e) {
      return JpegMultiPage.NUMBERED;
    }
  }

  public void setJpegMultiPage(JpegMultiPage mode) {
    prefs.edit().putString(KEY_JPEG_MULTIPAGE, mode.name()).apply();
  }

  /** Normalized (0..1) corners TL, TR, BR, BL as {@code [4][2]}, or {@code null} if not set. */
  public double[][] getFixedCorners() {
    String s = prefs.getString(KEY_FIXED_CORNERS, null);
    if (s == null) return null;
    String[] parts = s.split(",");
    if (parts.length != 8) return null;
    try {
      double[][] c = new double[4][2];
      for (int i = 0; i < 8; i++) c[i / 2][i % 2] = Double.parseDouble(parts[i]);
      return c;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /**
   * Zoom ratio the fixed corners were memorized at; 1 for framings memorized before it was stored
   * (batch mode always captured at 1x then).
   */
  public float getFixedZoom() {
    return prefs.getFloat(KEY_FIXED_ZOOM, 1.0f);
  }

  /** Whether two zoom ratios are the same, apart from rounding. */
  public static boolean isSameZoom(float a, float b) {
    return Math.abs(a - b) < ZOOM_TOLERANCE;
  }

  private void setFixedCorners(double[][] normalized, float zoom) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 2; j++) {
        if (sb.length() > 0) sb.append(',');
        sb.append(normalized[i][j]);
      }
    }
    prefs.edit().putString(KEY_FIXED_CORNERS, sb.toString()).putFloat(KEY_FIXED_ZOOM, zoom).apply();
  }

  /** Stores corners given in pixels of a {@code w}x{@code h} image, normalized and clamped. */
  public void setFixedCornersFromPixels(@NonNull Point[] corners, int w, int h, float zoom) {
    setFixedCorners(normalize(corners, w, h), zoom);
  }

  /** Pixels of a {@code w}x{@code h} image to normalized (0..1, clamped) {@code [4][2]}. */
  @NonNull
  public static double[][] normalize(@NonNull Point[] corners, int w, int h) {
    double[][] n = new double[4][2];
    for (int i = 0; i < 4; i++) {
      n[i][0] = Math.max(0.0, Math.min(1.0, corners[i].x / w));
      n[i][1] = Math.max(0.0, Math.min(1.0, corners[i].y / h));
    }
    return n;
  }

  /** Inverse of {@link #normalize}. */
  @NonNull
  public static Point[] denormalize(@NonNull double[][] norm, int w, int h) {
    Point[] p = new Point[4];
    for (int i = 0; i < 4; i++) p[i] = new Point(norm[i][0] * w, norm[i][1] * h);
    return p;
  }
}
