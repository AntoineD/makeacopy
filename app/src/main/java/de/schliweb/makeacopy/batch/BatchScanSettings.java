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

/** Settings of the voice batch scan mode (prefs file {@code voice_batch}). */
public final class BatchScanSettings {

  public enum CropMode {
    AUTO,
    FIXED
  }

  private static final String PREFS = "voice_batch";
  private static final String KEY_CROP_MODE = "crop_mode";
  private static final String KEY_FIXED_CORNERS = "fixed_corners";
  private static final String KEY_OCR = "ocr";
  private static final String KEY_JPEG = "jpeg";

  private final SharedPreferences prefs;

  public BatchScanSettings(Context ctx) {
    prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  public CropMode getCropMode() {
    try {
      return CropMode.valueOf(prefs.getString(KEY_CROP_MODE, CropMode.AUTO.name()));
    } catch (IllegalArgumentException e) {
      return CropMode.AUTO;
    }
  }

  public void setCropMode(CropMode mode) {
    prefs.edit().putString(KEY_CROP_MODE, mode.name()).apply();
  }

  public boolean isOcrEnabled() {
    return prefs.getBoolean(KEY_OCR, false);
  }

  public void setOcrEnabled(boolean enabled) {
    prefs.edit().putBoolean(KEY_OCR, enabled).apply();
  }

  public boolean isJpeg() {
    return prefs.getBoolean(KEY_JPEG, false);
  }

  public void setJpeg(boolean jpeg) {
    prefs.edit().putBoolean(KEY_JPEG, jpeg).apply();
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

  public void setFixedCorners(double[][] normalized) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 2; j++) {
        if (sb.length() > 0) sb.append(',');
        sb.append(normalized[i][j]);
      }
    }
    prefs.edit().putString(KEY_FIXED_CORNERS, sb.toString()).apply();
  }
}
