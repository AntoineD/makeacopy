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
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.corners.CornerDetectorFactory;
import de.schliweb.makeacopy.ml.corners.DetectionResult;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.export.BackgroundOcr;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.ui.export.ScanLibraryIndexer;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.utils.export.InboxExporter;
import de.schliweb.makeacopy.utils.export.PageFormat;
import de.schliweb.makeacopy.utils.export.PdfCreator;
import de.schliweb.makeacopy.utils.export.PdfQualityPreset;
import de.schliweb.makeacopy.utils.export.ScanPersister;
import de.schliweb.makeacopy.utils.export.jpeg.JpegExportOptions;
import de.schliweb.makeacopy.utils.export.jpeg.JpegExporter;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.image.DocumentCleanupMode;
import de.schliweb.makeacopy.utils.image.ImageLoader;
import de.schliweb.makeacopy.utils.image.ImageOps;
import de.schliweb.makeacopy.utils.ocr.MultiColumnOcrPrefs;
import de.schliweb.makeacopy.utils.ocr.OCRHelper;
import de.schliweb.makeacopy.utils.ocr.OcrRecognitionPipeline;
import de.schliweb.makeacopy.utils.ocr.RecognizedWord;
import java.io.File;
import java.util.List;
import java.util.UUID;

/**
 * Processes one captured page of the voice batch scan mode. All methods block and must be called
 * off the main thread, one page at a time.
 *
 * <p>Steps: decode (EXIF) → crop (AUTO / FIXED) → warp → optional OCR → persist in the registry →
 * export to the inbox folder (PDF or JPEG) → index in the library.
 */
public final class BatchScanPipeline {

  private static final String TAG = "BatchScanPipeline";

  /** A saved page; kept by the caller for {@code annule}. */
  public record Result(String scanId, Uri exportUri, String libraryId) {}

  /** Processing failure; {@code noDocument} when no document outline could be determined. */
  public static final class PipelineException extends Exception {
    public final boolean noDocument;

    PipelineException(String message, boolean noDocument) {
      super(message);
      this.noDocument = noDocument;
    }
  }

  private final Context app;
  private final DocQuadRunner docQuadRunner;
  private final ScansRepository scansRepository;
  private final BatchScanSettings settings;
  private volatile double[][] lastCornersNormalized;

  public BatchScanPipeline(
      Context ctx,
      DocQuadRunner docQuadRunner,
      ScansRepository scansRepository,
      BatchScanSettings settings) {
    this.app = ctx.getApplicationContext();
    this.docQuadRunner = docQuadRunner;
    this.scansRepository = scansRepository;
    this.settings = settings;
  }

  /** Whether the inbox folder is set and writable. */
  public static boolean isInboxReady(Context ctx) {
    String s = ExportPrefsHelper.getInboxUri(ctx);
    return s != null && InboxExporter.hasValidPermission(ctx, Uri.parse(s));
  }

  /**
   * Detects the document in a capture and returns normalized corners TL,TR,BR,BL, or {@code null}.
   * Deletes the file.
   */
  @Nullable
  public double[][] detectNormalized(@NonNull File captureFile) {
    Bitmap bmp = null;
    try {
      bmp = ImageLoader.decode(app, captureFile.getAbsolutePath(), null);
      return bmp == null ? null : detect(bmp);
    } finally {
      recycle(bmp);
      //noinspection ResultOfMethodCallIgnored
      captureFile.delete();
    }
  }

  /** Runs the whole pipeline for one capture file (deleted afterwards). */
  @NonNull
  public Result process(@NonNull File captureFile) throws PipelineException {
    Bitmap source = null;
    Bitmap warped = null;
    Uri exportUri = null;
    String scanId = null;
    try {
      source = ImageLoader.decode(app, captureFile.getAbsolutePath(), null);
      if (source == null) throw new PipelineException("decode failed", false);

      Point[] corners = resolveCorners(source);
      warped =
          ImageOps.applyPerspectiveCorrection(
              source, corners, ImageOps.WarpMode.AUTO_PROJECTIVE, null);
      if (warped == null) throw new PipelineException("warp failed", false);
      if (warped != source) {
        recycle(source);
        source = null;
      }

      String ocrText = null;
      List<RecognizedWord> words = null;
      if (settings.isOcrEnabled()) {
        OCRHelper helper = new OCRHelper(app);
        try {
          helper.setLanguage(BackgroundOcr.language(app));
          OcrRecognitionPipeline.Attempt best =
              OcrRecognitionPipeline.recognizeBestRotation(
                      helper, warped, new OcrRecognitionPipeline.Options(false), () -> false)
                  .best();
          if (best != null && best.result() != null) {
            ocrText = best.result().text;
            words = best.result().words;
          }
        } catch (Throwable t) {
          Log.w(TAG, "OCR failed, exporting without text layer", t);
        } finally {
          helper.shutdown();
        }
      }

      scanId = UUID.randomUUID().toString();
      CompletedScan inMemory =
          new CompletedScan(
              scanId,
              null,
              0,
              null,
              null,
              null,
              System.currentTimeMillis(),
              warped.getWidth(),
              warped.getHeight(),
              warped,
              2,
              "baked",
              CompletedScan.SOURCE_CAMERA,
              CompletedScan.NO_PDF_PAGE,
              CompletedScan.STATUS_IMPORTED);
      try {
        ScanPersister.persist(app, inMemory, ocrText, words);
      } catch (Exception e) {
        throw new PipelineException("persist failed: " + e.getMessage(), false);
      }

      exportUri = exportToInbox(warped, words);
      String baseName = displayBaseName(exportUri);
      String libraryId =
          ScanLibraryIndexer.index(app, scansRepository, baseName, 1, exportUri, ocrText, baseName);
      return new Result(scanId, exportUri, libraryId);
    } catch (PipelineException e) {
      cleanupPartial(scanId, exportUri);
      throw e;
    } catch (Throwable t) {
      Log.w(TAG, "Pipeline failed", t);
      cleanupPartial(scanId, exportUri);
      throw new PipelineException(String.valueOf(t.getMessage()), false);
    } finally {
      recycle(source);
      recycle(warped);
      //noinspection ResultOfMethodCallIgnored
      captureFile.delete();
    }
  }

  /** Removes everything a result created: library entry, registry entry + files, exported file. */
  public void undo(@NonNull Result r) {
    try {
      if (r.libraryId() != null) scansRepository.deleteScan(app, r.libraryId());
    } catch (Throwable t) {
      Log.w(TAG, "undo: library", t);
    }
    deleteRegistryAndFiles(r.scanId());
    deleteDocument(r.exportUri());
  }

  // ---- internals ----

  private Point[] resolveCorners(Bitmap bmp) throws PipelineException {
    final int w = bmp.getWidth();
    final int h = bmp.getHeight();
    double[][] norm;
    if (settings.getCropMode() == BatchScanSettings.CropMode.FIXED) {
      norm = settings.getFixedCorners();
      if (norm == null) throw new PipelineException("no fixed framing stored", true);
    } else {
      norm = detect(bmp);
      if (norm != null) {
        lastCornersNormalized = norm;
      } else {
        norm = lastCornersNormalized;
        if (norm == null) throw new PipelineException("no document found", true);
      }
    }
    Point[] p = new Point[4];
    for (int i = 0; i < 4; i++) p[i] = new Point(norm[i][0] * w, norm[i][1] * h);
    return p;
  }

  @Nullable
  private double[][] detect(Bitmap bmp) {
    try {
      DetectionResult r = CornerDetectorFactory.forCrop(app, docQuadRunner).detect(bmp, app);
      if (r == null
          || !r.success
          || r.cornersOriginalTLTRBRBL == null
          || r.cornersOriginalTLTRBRBL.length != 4) {
        return null;
      }
      double[][] n = new double[4][2];
      for (int i = 0; i < 4; i++) {
        n[i][0] = r.cornersOriginalTLTRBRBL[i][0] / bmp.getWidth();
        n[i][1] = r.cornersOriginalTLTRBRBL[i][1] / bmp.getHeight();
      }
      return n;
    } catch (Throwable t) {
      Log.w(TAG, "detection failed", t);
      return null;
    }
  }

  private Uri exportToInbox(Bitmap bmp, @Nullable List<RecognizedWord> words)
      throws PipelineException {
    String treeStr = ExportPrefsHelper.getInboxUri(app);
    if (treeStr == null) throw new PipelineException("no inbox folder", false);
    Uri tree = Uri.parse(treeStr);
    if (!InboxExporter.hasValidPermission(app, tree)) {
      throw new PipelineException("inbox permission lost", false);
    }
    boolean jpeg = settings.isJpeg();
    String baseName =
        InboxExporter.buildInboxBaseName(ExportPrefsHelper.getInboxFilenameTemplate(app));
    Uri target =
        InboxExporter.createFileInInbox(
            app, tree, jpeg ? "image/jpeg" : "application/pdf", baseName, jpeg ? ".jpg" : ".pdf");
    if (target == null) throw new PipelineException("cannot create inbox file", false);

    Uri out = null;
    try {
      if (jpeg) {
        JpegExportOptions options = new JpegExportOptions();
        options.mode = ExportPrefsHelper.resolveJpegMode(app);
        options.forceGrayscaleJpeg = ExportPrefsHelper.isJpegOutputGrayscale(app);
        options.cleanupMode = ExportPrefsHelper.resolveCleanupMode(app);
        out = JpegExporter.export(app, bmp, options, target);
      } else {
        PdfQualityPreset preset = ExportPrefsHelper.resolvePreset(app, 1);
        boolean[] grayBw =
            ExportPrefsHelper.resolveGrayAndBwFlags(
                app, preset.forceGrayscale, ExportPrefsHelper.isGrayscaleFromPdfMode(app));
        DocumentCleanupMode cleanup = ExportPrefsHelper.resolveCleanupMode(app);
        PageFormat pageFormat = ExportPrefsHelper.resolvePageFormat(app);
        out =
            PdfCreator.createSearchablePdf(
                app,
                bmp,
                words != null && !words.isEmpty() ? words : null,
                target,
                preset.jpegQuality,
                grayBw[0],
                grayBw[1],
                preset.targetDpi,
                pageFormat,
                cleanup,
                MultiColumnOcrPrefs.isEnabled(app));
      }
    } catch (Throwable t) {
      Log.w(TAG, "export failed", t);
    }
    if (out == null) {
      deleteDocument(target);
      throw new PipelineException("export failed", false);
    }
    return out;
  }

  private String displayBaseName(Uri uri) {
    String name = de.schliweb.makeacopy.utils.infra.FileUtils.getDisplayNameFromUri(app, uri);
    return name != null ? name : "scan";
  }

  private void cleanupPartial(@Nullable String scanId, @Nullable Uri exportUri) {
    if (scanId != null) deleteRegistryAndFiles(scanId);
    deleteDocument(exportUri);
  }

  private void deleteRegistryAndFiles(String scanId) {
    try {
      CompletedScansRegistry.get(app).remove(scanId);
    } catch (Throwable t) {
      Log.w(TAG, "registry remove failed", t);
    }
    deleteRecursively(new File(app.getFilesDir(), "scans/" + scanId));
  }

  private void deleteDocument(@Nullable Uri uri) {
    if (uri == null) return;
    try {
      DocumentsContract.deleteDocument(app.getContentResolver(), uri);
    } catch (Throwable t) {
      Log.w(TAG, "export delete failed", t);
    }
  }

  private static void deleteRecursively(File f) {
    File[] kids = f.listFiles();
    if (kids != null) for (File k : kids) deleteRecursively(k);
    //noinspection ResultOfMethodCallIgnored
    f.delete();
  }

  private static void recycle(@Nullable Bitmap b) {
    if (b != null && !b.isRecycled()) b.recycle();
  }
}
