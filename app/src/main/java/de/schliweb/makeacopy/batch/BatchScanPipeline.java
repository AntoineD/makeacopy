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
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.crop.TrapezoidSelectionView;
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
import de.schliweb.makeacopy.utils.infra.FileUtils;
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
 *
 * <p>In AUTO crop mode, when no document is detected on a page the corners of the previous
 * successful detection are reused (intended: the phone stands still, so a page that is hard to
 * detect, e.g. blank, keeps the previous framing). Only the very first page can fail with "no
 * document".
 *
 * <p>Holds one lazily created {@link OCRHelper} reused across pages (avoids reloading the OCR
 * models per page); call {@link #close()} when the pipeline is no longer needed.
 */
public final class BatchScanPipeline {

  private static final String TAG = "BatchScanPipeline";

  /** A saved page; kept by the caller for {@code annule}. */
  public record Result(String scanId, Uri exportUri, String libraryId) {}

  /** Where the corners used for a page came from. */
  public enum CornersSource {
    DETECTED,
    FIXED,
    FALLBACK_PREVIOUS
  }

  /**
   * Receives the resolved corners of each page, on the processing thread. The listener owns {@code
   * preview} (the page downscaled to {@link ImageOps#DETECTION_MAX_EDGE}) and must recycle it. No
   * preview is built while no listener is set.
   */
  public interface DetectionListener {
    void onCornersResolved(
        @NonNull Bitmap preview, @NonNull Point[] cornersInPreview, @NonNull CornersSource source);
  }

  /** Corners (pixels of the full page) with their origin. */
  private record ResolvedCorners(Point[] corners, CornersSource source) {}

  /** Why a page could not be processed. */
  public enum Reason {
    /** No document outline could be determined. */
    NO_DOCUMENT,
    /** FIXED crop mode but no framing was memorized. */
    NO_FRAMING,
    OTHER
  }

  /** Processing failure, classified by {@link Reason}. */
  public static final class PipelineException extends Exception {
    public final Reason reason;

    PipelineException(String message, Reason reason) {
      super(message);
      this.reason = reason;
    }
  }

  /** Per-page stage durations in ms (0 = stage not run) for the timing log line. */
  private static final class PageTimings {
    final long start = SystemClock.elapsedRealtime();
    long decode, prescale, preview, warp, ocr, persist, export, index;
    final BatchCornerDetector.Timings det = new BatchCornerDetector.Timings();
    String mode = "?";
    String source = "-";
    int w, h;
    boolean ocrOn;
    boolean jpeg;

    String format(String prefix) {
      return prefix
          + (SystemClock.elapsedRealtime() - start)
          + " decode="
          + decode
          + " prescale="
          + prescale
          + " docquad="
          + det.docQuadMs
          + " refine="
          + det.refineMs
          + " preview="
          + preview
          + " warp="
          + warp
          + " ocr="
          + ocr
          + " persist="
          + persist
          + " export="
          + export
          + " index="
          + index
          + " | mode="
          + mode
          + " source="
          + source
          + " size="
          + w
          + "x"
          + h
          + " ocr="
          + (ocrOn ? "on" : "off")
          + " format="
          + (jpeg ? "JPEG" : "PDF");
    }
  }

  private final Context app;
  private final ScansRepository scansRepository;
  private final BatchScanSettings settings;
  private final BatchCornerDetector detector;
  private volatile DetectionListener detectionListener;

  /** Corners of the last successful AUTO detection; fallback for pages without detection. */
  private double[][] lastCornersNormalized;

  private OCRHelper ocrHelper;

  public BatchScanPipeline(
      Context ctx,
      DocQuadRunner docQuadRunner,
      ScansRepository scansRepository,
      BatchScanSettings settings) {
    this.app = ctx.getApplicationContext();
    this.scansRepository = scansRepository;
    this.settings = settings;
    this.detector = new BatchCornerDetector(app, docQuadRunner);
  }

  /** Sets the listener notified for every page once its corners are known (may be null). */
  public void setDetectionListener(@Nullable DetectionListener l) {
    this.detectionListener = l;
  }

  /** Releases the OCR engine. Call on the processing thread after the last page. */
  public void close() {
    if (ocrHelper != null) {
      ocrHelper.shutdown();
      ocrHelper = null;
    }
  }

  /** Whether the inbox folder is set and writable. */
  public static boolean isInboxReady(Context ctx) {
    String s = ExportPrefsHelper.getInboxUri(ctx);
    return s != null && InboxExporter.hasValidPermission(ctx, Uri.parse(s));
  }

  /** Runs the whole pipeline for one capture file (deleted afterwards). */
  @NonNull
  public Result process(@NonNull File captureFile) throws PipelineException {
    Bitmap source = null;
    Bitmap warped = null;
    Bitmap prescaled = null;
    Uri exportUri = null;
    String scanId = null;
    final PageTimings tm = new PageTimings();
    try {
      long t = SystemClock.elapsedRealtime();
      source = ImageLoader.decode(app, captureFile.getAbsolutePath(), null);
      tm.decode = SystemClock.elapsedRealtime() - t;
      if (source == null) throw new PipelineException("decode failed", Reason.OTHER);

      DetectionListener listener = detectionListener;
      int w = source.getWidth();
      int h = source.getHeight();
      tm.w = w;
      tm.h = h;
      tm.ocrOn = settings.isOcrEnabled();
      tm.jpeg = settings.isJpeg();
      float scale = ImageOps.detectionScale(w, h);
      // Read once: a settings change mid-page must not mix the two modes.
      final boolean fixedMode = settings.getCropMode() == BatchScanSettings.CropMode.FIXED;
      final Point[] fixedCorners = fixedMode ? settings.getFixedCornersPixels(w, h) : null;
      tm.mode = fixedMode ? "FIXED" : "AUTO";
      boolean needDetection = !fixedMode;
      // One downscaled copy per page, shared by detection and preview.
      if (scale < 1f && (needDetection || listener != null)) {
        t = SystemClock.elapsedRealtime();
        prescaled =
            Bitmap.createScaledBitmap(source, Math.round(w * scale), Math.round(h * scale), true);
        tm.prescale = SystemClock.elapsedRealtime() - t;
      }
      ResolvedCorners resolved =
          resolveCorners(source, prescaled, scale, fixedMode, fixedCorners, tm.det);
      tm.source = resolved.source().name();
      if (listener != null) {
        Bitmap preview = prescaled;
        prescaled = null; // ownership passes to the listener
        t = SystemClock.elapsedRealtime();
        reportCorners(listener, source, preview, scale, resolved);
        tm.preview = SystemClock.elapsedRealtime() - t;
      }
      t = SystemClock.elapsedRealtime();
      warped =
          ImageOps.applyPerspectiveCorrection(
              source, resolved.corners(), ImageOps.WarpMode.AUTO_PROJECTIVE, null);
      tm.warp = SystemClock.elapsedRealtime() - t;
      if (warped == null) throw new PipelineException("warp failed", Reason.OTHER);
      if (warped != source) {
        recycle(source);
        source = null;
      }

      String ocrText = null;
      List<RecognizedWord> words = null;
      if (tm.ocrOn) {
        t = SystemClock.elapsedRealtime();
        try {
          OcrRecognitionPipeline.Attempt best =
              OcrRecognitionPipeline.recognizeBestRotation(
                      ocrHelper(), warped, new OcrRecognitionPipeline.Options(false), () -> false)
                  .best();
          if (best != null && best.result() != null) {
            ocrText = best.result().text;
            words = best.result().words;
          }
        } catch (Throwable e) {
          Log.w(TAG, "OCR failed, exporting without text layer", e);
        }
        tm.ocr = SystemClock.elapsedRealtime() - t;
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
      t = SystemClock.elapsedRealtime();
      ScanPersister.persist(app, inMemory, ocrText, words);
      tm.persist = SystemClock.elapsedRealtime() - t;

      t = SystemClock.elapsedRealtime();
      exportUri = createInboxTarget();
      exportUri = writeExport(warped, words, exportUri);
      String baseName = displayBaseName(exportUri);
      tm.export = SystemClock.elapsedRealtime() - t;
      t = SystemClock.elapsedRealtime();
      String libraryId =
          ScanLibraryIndexer.index(app, scansRepository, baseName, 1, exportUri, ocrText, baseName);
      tm.index = SystemClock.elapsedRealtime() - t;
      Log.i(TAG, tm.format("page timings ms: total="));
      return new Result(scanId, exportUri, libraryId);
    } catch (Throwable e) {
      Log.w(
          TAG, tm.format("page FAILED (" + e.getClass().getSimpleName() + ") timings ms: total="));
      cleanupPartial(scanId, exportUri);
      if (e instanceof PipelineException pe) throw pe;
      Log.w(TAG, "Pipeline failed", e);
      throw new PipelineException(String.valueOf(e.getMessage()), Reason.OTHER);
    } finally {
      recycle(source);
      recycle(warped);
      recycle(prescaled);
      //noinspection ResultOfMethodCallIgnored
      captureFile.delete();
    }
  }

  /** Removes everything a result created: library entry, registry entry + files, exported file. */
  public void undo(@NonNull Result r) {
    quietly(
        "undo: library",
        () -> {
          if (r.libraryId() != null) scansRepository.deleteScan(app, r.libraryId());
        });
    RegistryCleaner.removeEntryAndFiles(app, r.scanId());
    deleteDocument(r.exportUri());
  }

  // ---- internals ----

  /**
   * @param prescaled {@code source} scaled by {@code scale}; {@code null} when {@code scale} is 1
   *     (then {@code source} itself is used)
   */
  private ResolvedCorners resolveCorners(
      Bitmap source,
      @Nullable Bitmap prescaled,
      float scale,
      boolean fixedMode,
      @Nullable Point[] fixed,
      BatchCornerDetector.Timings det)
      throws PipelineException {
    final int w = source.getWidth();
    final int h = source.getHeight();
    if (fixedMode) {
      if (fixed == null) throw new PipelineException("no fixed framing stored", Reason.NO_FRAMING);
      return new ResolvedCorners(fixed, CornersSource.FIXED);
    }
    Point[] detected = detector.detect(source, prescaled != null ? prescaled : source, scale, det);
    if (detected != null) {
      lastCornersNormalized = BatchScanSettings.normalize(detected, w, h);
      return new ResolvedCorners(detected, CornersSource.DETECTED);
    }
    if (lastCornersNormalized == null) {
      throw new PipelineException("no document found", Reason.NO_DOCUMENT);
    }
    return new ResolvedCorners(
        BatchScanSettings.denormalize(lastCornersNormalized, w, h),
        CornersSource.FALLBACK_PREVIOUS);
  }

  /**
   * Hands the downscaled page and its corners to the listener, which takes ownership of {@code
   * prescaled} (or of a copy of {@code source} when no downscaling was needed); never throws.
   */
  private void reportCorners(
      DetectionListener listener,
      Bitmap source,
      @Nullable Bitmap prescaled,
      float scale,
      ResolvedCorners resolved) {
    Bitmap preview = prescaled;
    try {
      if (preview == null) preview = source.copy(Bitmap.Config.ARGB_8888, false);
      if (preview == null) return;
      Point[] inPreview = new Point[4];
      for (int i = 0; i < 4; i++) inPreview[i] = resolved.corners()[i].clone();
      TrapezoidSelectionView.scaleImageQuad(inPreview, scale);
      Bitmap handed = preview;
      preview = null;
      listener.onCornersResolved(handed, inPreview, resolved.source());
    } catch (Throwable t) {
      Log.w(TAG, "detection preview failed", t);
      recycle(preview);
    }
  }

  private OCRHelper ocrHelper() {
    if (ocrHelper == null) {
      ocrHelper = new OCRHelper(app);
      ocrHelper.setLanguage(BackgroundOcr.language(app));
    }
    return ocrHelper;
  }

  /** The inbox tree Uri; throws if it is not set or not writable. */
  private Uri requireInboxTree() throws PipelineException {
    String treeStr = ExportPrefsHelper.getInboxUri(app);
    if (treeStr == null) throw new PipelineException("no inbox folder", Reason.OTHER);
    Uri tree = Uri.parse(treeStr);
    if (!InboxExporter.hasValidPermission(app, tree)) {
      throw new PipelineException("inbox permission lost", Reason.OTHER);
    }
    return tree;
  }

  private Uri createInboxTarget() throws PipelineException {
    Uri tree = requireInboxTree();
    boolean jpeg = settings.isJpeg();
    String baseName =
        InboxExporter.buildInboxBaseName(ExportPrefsHelper.getInboxFilenameTemplate(app));
    Uri target =
        InboxExporter.createFileInInbox(
            app, tree, jpeg ? "image/jpeg" : "application/pdf", baseName, jpeg ? ".jpg" : ".pdf");
    if (target == null) throw new PipelineException("cannot create inbox file", Reason.OTHER);
    return target;
  }

  /**
   * Writes the page into {@code target}. Mirrors the single-page branch of the PDF export in {@code
   * ui/export/ExportFragment} (~l.1680-1710) and {@code performJpegExport}; changes there must be
   * mirrored here.
   */
  private Uri writeExport(Bitmap bmp, @Nullable List<RecognizedWord> words, Uri target)
      throws Exception {
    boolean jpeg = settings.isJpeg();
    Uri out;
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
    if (out == null) throw new PipelineException("export failed", Reason.OTHER);
    return out;
  }

  private String displayBaseName(Uri uri) {
    String name = FileUtils.getDisplayNameFromUri(app, uri);
    if (name == null || name.isEmpty()) return "scan";
    int dot = name.lastIndexOf('.');
    return dot > 0 ? name.substring(0, dot) : name;
  }

  private void cleanupPartial(@Nullable String scanId, @Nullable Uri exportUri) {
    if (scanId != null) RegistryCleaner.removeEntryAndFiles(app, scanId);
    deleteDocument(exportUri);
  }

  private static void quietly(String what, ThrowingRunnable r) {
    try {
      r.run();
    } catch (Throwable t) {
      Log.w(TAG, what, t);
    }
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private void deleteDocument(@Nullable Uri uri) {
    if (uri == null) return;
    quietly(
        "export delete failed",
        () -> DocumentsContract.deleteDocument(app.getContentResolver(), uri));
  }

  private static void recycle(@Nullable Bitmap b) {
    if (b != null && !b.isRecycled()) b.recycle();
  }
}
