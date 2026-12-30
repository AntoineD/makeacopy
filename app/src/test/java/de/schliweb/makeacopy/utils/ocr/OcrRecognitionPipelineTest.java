/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.utils.ocr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.RectF;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Unit tests for the pure decision logic of {@link OcrRecognitionPipeline}. */
public class OcrRecognitionPipelineTest {

  private static OCRHelper.OcrResultWords result(String text, Integer meanConf, int wordCount) {
    List<RecognizedWord> words = new ArrayList<>();
    for (int i = 0; i < wordCount; i++) {
      words.add(new RecognizedWord("w" + i, new RectF(), 90f));
    }
    return new OCRHelper.OcrResultWords(text, meanConf, words);
  }

  // ==================== isBetterResult ====================

  @Test
  public void isBetterResult_anyCandidateBeatsNoResult() {
    assertTrue(OcrRecognitionPipeline.isBetterResult(result("", 0, 0), null));
  }

  @Test
  public void isBetterResult_contentBeatsEmptyRegardlessOfConfidence() {
    assertTrue(OcrRecognitionPipeline.isBetterResult(result("abc", 10, 1), result("  ", 95, 0)));
    assertFalse(OcrRecognitionPipeline.isBetterResult(result("  ", 95, 0), result("abc", 10, 1)));
  }

  @Test
  public void isBetterResult_higherConfidenceWins() {
    assertTrue(OcrRecognitionPipeline.isBetterResult(result("abc", 80, 1), result("abcdef", 70, 5)));
    assertFalse(OcrRecognitionPipeline.isBetterResult(result("abcdef", 70, 5), result("abc", 80, 1)));
  }

  @Test
  public void isBetterResult_equalConfidence_moreWordsThenLongerTextWins() {
    assertTrue(OcrRecognitionPipeline.isBetterResult(result("abc", 80, 3), result("abcdef", 80, 2)));
    assertTrue(OcrRecognitionPipeline.isBetterResult(result("abcdef", 80, 2), result("abc", 80, 2)));
    assertFalse(OcrRecognitionPipeline.isBetterResult(result("abc", 80, 2), result("abc", 80, 2)));
  }

  @Test
  public void isBetterResult_nullConfidenceCountsAsZero() {
    assertFalse(OcrRecognitionPipeline.isBetterResult(result("abc", null, 1), result("abc", 5, 1)));
  }

  // ==================== hasContent ====================

  @Test
  public void hasContent_wordsOrNonBlankText() {
    assertTrue(OcrRecognitionPipeline.hasContent(result(null, 0, 1)));
    assertTrue(OcrRecognitionPipeline.hasContent(result("abc", 0, 0)));
    assertFalse(OcrRecognitionPipeline.hasContent(result(" \n", 90, 0)));
    assertFalse(OcrRecognitionPipeline.hasContent(null, null));
  }

  // ==================== recognizeBestRotation ====================

  /** A bitmap of the Android stubs: enough to "rotate" without skipping the run. */
  private static Bitmap stubBitmap() throws Exception {
    Class<?> type = Class.forName("sun.misc.Unsafe");
    Field field = type.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    return (Bitmap)
        type.getMethod("allocateInstance", Class.class).invoke(field.get(null), Bitmap.class);
  }

  @Test
  public void recognizeBestRotation_failureAtTheCurrentOrientationIsRethrownAtOnce()
      throws Exception {
    Bitmap page = stubBitmap();
    int[] runs = {0};
    OCRHelper failing =
        new OCRHelper(null) {
          @Override
          public OcrResultWords runOcrWithWords(Bitmap bitmap) {
            runs[0]++;
            throw new OcrFailedException("run " + runs[0], null);
          }
        };
    OCRHelper.OcrFailedException e =
        assertThrows(
            OCRHelper.OcrFailedException.class,
            () ->
                OcrRecognitionPipeline.recognizeBestRotation(
                    failing, page, new OcrRecognitionPipeline.Options(true), () -> false));
    assertEquals("run 1", e.getMessage());
    assertEquals(1, runs[0]);
  }

  /** The stub rotations give no bitmap, which tells them apart from the current orientation. */
  private static OCRHelper failingWhenTurned(Bitmap page, OCRHelper.OcrResultWords upright) {
    return new OCRHelper(null) {
      @Override
      public OcrResultWords runOcrWithWords(Bitmap bitmap) {
        if (bitmap == page) return upright;
        throw new OcrFailedException("turned", null);
      }
    };
  }

  @Test
  public void recognizeBestRotation_toleratesAFailedRotationWhenThereIsContent() throws Exception {
    Bitmap page = stubBitmap();
    OCRHelper.OcrResultWords weak = result("abc", 10, 1);
    OcrRecognitionPipeline.Outcome outcome =
        OcrRecognitionPipeline.recognizeBestRotation(
            failingWhenTurned(page, weak),
            page,
            new OcrRecognitionPipeline.Options(true),
            () -> false);
    assertEquals(0, outcome.best().extraRotation());
  }

  @Test
  public void recognizeBestRotation_reportsAFailedRotationWhenNothingGaveContent()
      throws Exception {
    Bitmap page = stubBitmap();
    assertThrows(
        OCRHelper.OcrFailedException.class,
        () ->
            OcrRecognitionPipeline.recognizeBestRotation(
                failingWhenTurned(page, result("", 0, 0)),
                page,
                new OcrRecognitionPipeline.Options(true),
                () -> false));
  }

}
