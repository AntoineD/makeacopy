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
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.jobs.OcrBackgroundJobs;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.crop.TrapezoidSelectionView;
import de.schliweb.makeacopy.ui.export.BackgroundOcr;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.ui.export.ExportTxtHelper;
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
import de.schliweb.makeacopy.utils.image.ImageDecodeUtils;
import de.schliweb.makeacopy.utils.image.ImageLoader;
import de.schliweb.makeacopy.utils.image.ImageOps;
import de.schliweb.makeacopy.utils.infra.FileUtils;
import de.schliweb.makeacopy.utils.ocr.MultiColumnOcrPrefs;
import de.schliweb.makeacopy.utils.ocr.OCRHelper;
import de.schliweb.makeacopy.utils.ocr.OCRPostProcessor;
import de.schliweb.makeacopy.utils.ocr.OcrRecognitionPipeline;
import de.schliweb.makeacopy.utils.ocr.RecognizedWord;
import de.schliweb.makeacopy.utils.ocr.VerticalTextLayoutPolicy;
import de.schliweb.makeacopy.utils.ocr.WordsJson;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Processes the pages of the voice batch scan mode and exports documents. All methods block and
 * must be called off the main thread, one at a time.
 *
 * <p>Per page ({@link #processPage}): decode (EXIF) → crop (AUTO / FIXED) → warp → optional OCR →
 * persist in the registry. Per document ({@link #exportDocument}, once the document is closed, see
 * {@link BatchDocumentStack}): export to the inbox folder (PDF, or JPEG: numbered files / ZIP for
 * several pages; plus a TXT with the OCR text if asked for) → index in the library. OCR, format,
 * TXT and folder follow the app options ({@link ExportPrefsHelper}).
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

  /**
   * A saved page (in the registry); kept by the caller until its document is exported or the page
   * is undone. While its document has a single page it also holds the warped bitmap, so that the
   * export is identical to the one of a lone page; {@link #releaseBitmap()} drops it. The OCR
   * result is held in memory until the page's first successful export; it is read back from the
   * files persisted with the page if the document is exported again.
   */
  public static final class Page {
    private final CompletedScan persisted;
    private String ocrText;
    private List<RecognizedWord> words;
    private Bitmap warped;
    private boolean ocrFailed;
    private boolean cropGuessed;

    Page(
        CompletedScan persisted,
        @Nullable String ocrText,
        @Nullable List<RecognizedWord> words,
        @Nullable Bitmap warped) {
      this.persisted = persisted;
      this.ocrText = ocrText;
      this.words = words;
      this.warped = warped;
    }

    /**
     * A page rebuilt from the registry (recovery after a process death): no bitmap, no OCR result
     * in memory, everything is read back from the files persisted with the page.
     */
    public static Page fromPersisted(CompletedScan persisted) {
      return new Page(persisted, null, null, null);
    }

    public String scanId() {
      return persisted.id();
    }

    /** OCR was on but failed: the page is saved without text. Not known for a recovered page. */
    public boolean ocrFailed() {
      return ocrFailed;
    }

    /** No edges found: cropped with an earlier page's corners. Not known for a recovered page. */
    public boolean cropGuessed() {
      return cropGuessed;
    }

    /** Idempotent; executor thread only. */
    public void releaseBitmap() {
      recycle(warped);
      warped = null;
    }

    /** Drops the in-memory OCR result (persisted with the page); executor thread only. */
    void releaseOcr() {
      ocrText = null;
      words = null;
    }

    @Nullable
    String ocrText() {
      return ocrText != null ? ocrText : ExportTxtHelper.readPersistedPageText(persisted);
    }

    /** The OCR words, or {@code null} when there are none. */
    @Nullable
    List<RecognizedWord> words() {
      List<RecognizedWord> w = words;
      String path = persisted.ocrTextPath();
      if (w == null && path != null && "words_json".equalsIgnoreCase(persisted.ocrFormat())) {
        try {
          w = WordsJson.parseFile(new File(path));
        } catch (Exception e) {
          Log.w(TAG, "cannot read OCR words of page " + scanId(), e);
        }
      }
      return w != null && !w.isEmpty() ? w : null;
    }
  }

  /**
   * What a document export created, to delete it again ({@link #unexport}).
   *
   * @param displayName name of the (first) exported file
   */
  public record ExportHandle(
      List<Uri> uris, List<String> libraryIds, String displayName, int pageCount) {}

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
    OTHER;

    /** The same photo and settings cannot give another answer; anything else may pass. */
    public boolean isDefinitive() {
      return this != OTHER;
    }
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
    long decode, prescale, preview, warp, ocr, persist;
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

  /** The fallback corners (normalized) of pages without detection, or {@code null}. */
  @Nullable
  public double[][] lastCorners() {
    return lastCornersNormalized;
  }

  /** Sets the fallback corners, to carry them over to the processing after a process death. */
  public void seedCorners(@Nullable double[][] corners) {
    lastCornersNormalized = corners;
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

  /**
   * Runs the per-page pipeline for one capture file. The file is left to the caller, which deletes
   * it once the page is in the journal or its failure is final. The page is saved in the registry,
   * under {@link BatchCaptureStore#pageId} (replacing what an earlier, interrupted attempt left),
   * but not exported: see {@link #exportDocument}. {@code crop} are the settings of the time of the
   * capture: the page may have waited in the queue while they were changed.
   */
  @NonNull
  public Page processPage(@NonNull File captureFile, @NonNull BatchScanSettings.CropSpec crop)
      throws PipelineException {
    Bitmap source = null;
    Bitmap warped = null;
    Bitmap prescaled = null;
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
      tm.ocrOn = !ExportPrefsHelper.isSkipOcr(app);
      tm.jpeg = ExportPrefsHelper.isExportAsJpeg(app);
      float scale = ImageOps.detectionScale(w, h);
      final boolean fixedMode = crop.mode() == BatchScanSettings.CropMode.FIXED;
      final double[][] normalized = crop.fixedCorners();
      final Point[] fixedCorners =
          fixedMode && normalized != null ? BatchScanSettings.denormalize(normalized, w, h) : null;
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
      warped = warp(source, resolved.corners(), crop.aspect());
      tm.warp = SystemClock.elapsedRealtime() - t;
      if (warped == null) throw new PipelineException("warp failed", Reason.OTHER);
      if (warped != source) recycle(source);
      source = null; // either recycled, or now owned as `warped`

      String ocrText = null;
      List<RecognizedWord> words = null;
      boolean ocrFailed = false;
      if (tm.ocrOn) {
        t = SystemClock.elapsedRealtime();
        try {
          OcrRecognitionPipeline.Attempt best =
              preferZeroRotationForVerticalText(
                  OcrRecognitionPipeline.recognizeBestRotation(
                      ocrHelper(), warped, OcrBackgroundJobs.readJobPrefs(app), () -> false));
          if (best != null && OcrRecognitionPipeline.hasContent(best.result())) {
            if (best.extraRotation() != 0) {
              // "OCR auto-rotate (also apply to export)": the words are in the coordinates of the
              // turned page, so the page is turned with them
              Bitmap upright = OcrRecognitionPipeline.rotateBitmap(warped, best.extraRotation());
              if (upright != warped) recycle(warped);
              warped = upright;
            }
            words = best.result().words;
            // As the OCR screen: the text follows the page layout (lines, columns if asked for),
            // not the order in which the boxes were detected
            ocrText =
                words != null && !words.isEmpty()
                    ? OCRPostProcessor.wordsToText(words, MultiColumnOcrPrefs.isEnabled(app))
                    : best.result().text;
          }
        } catch (Throwable e) {
          Log.w(TAG, "OCR failed, exporting without text layer", e);
          ocrFailed = true;
          ocrText = null; // a partial result is dropped
          words = null;
        }
        tm.ocr = SystemClock.elapsedRealtime() - t;
      }

      scanId = BatchCaptureStore.pageId(captureFile);
      // What a killed attempt left under this id would hide a failed save, or keep its OCR files
      if (new File(app.getFilesDir(), "scans/" + scanId).exists()
          || CompletedScansRegistry.get(app).findById(scanId) != null) {
        RegistryCleaner.removeEntryAndFiles(app, scanId);
      }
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
      // No cleaned preview: the batch export does not read it
      CompletedScan persisted = ScanPersister.persist(app, inMemory, ocrText, words, false);
      tm.persist = SystemClock.elapsedRealtime() - t;
      // persist() only logs a failed registry insert; an unlisted page could not be recovered
      if (CompletedScansRegistry.get(app).findById(scanId) == null) {
        throw new PipelineException("page could not be saved", Reason.OTHER);
      }
      Log.i(TAG, tm.format("page timings ms: total="));
      Page page = new Page(persisted, ocrText, words, warped);
      page.ocrFailed = ocrFailed;
      page.cropGuessed = resolved.source() == CornersSource.FALLBACK_PREVIOUS;
      warped = null; // ownership passes to the page
      return page;
    } catch (Throwable e) {
      Log.w(
          TAG, tm.format("page FAILED (" + e.getClass().getSimpleName() + ") timings ms: total="));
      if (scanId != null) RegistryCleaner.removeEntryAndFiles(app, scanId);
      if (e instanceof PipelineException pe) throw pe;
      Log.w(TAG, "Pipeline failed", e);
      throw new PipelineException(String.valueOf(e.getMessage()), Reason.OTHER);
    } finally {
      recycle(source);
      recycle(warped);
      recycle(prescaled);
    }
  }

  /** Removes a page: registry entry and files (and its in-memory bitmap). */
  public void undoPage(@NonNull Page page) {
    page.releaseBitmap();
    RegistryCleaner.removeEntryAndFiles(app, page.scanId());
  }

  /**
   * Exports a closed document to the inbox folder and indexes it in the library. The pages stay in
   * the registry; their in-memory bitmaps are released. On failure nothing is left in the inbox.
   *
   * <p>One page: exactly the former single-page path ({@link #writeExport}). Several pages: PDF, or
   * for JPEG {@link BatchScanSettings#getJpegMultiPage()}.
   */
  @NonNull
  public ExportHandle exportDocument(@NonNull List<Page> pages) throws PipelineException {
    if (pages.isEmpty()) throw new PipelineException("empty document", Reason.OTHER);
    final long start = SystemClock.elapsedRealtime();
    final boolean jpeg = ExportPrefsHelper.isExportAsJpeg(app);
    final boolean includeTxt = ExportPrefsHelper.isIncludeOcr(app);
    final BatchScanSettings.JpegMultiPage multi = settings.getJpegMultiPage();
    final ExportBuilder out = new ExportBuilder();
    try {
      if (pages.size() == 1) {
        exportSinglePage(pages.get(0), jpeg, out);
      } else if (!jpeg) {
        exportPdf(pages, out);
      } else if (multi == BatchScanSettings.JpegMultiPage.ZIP) {
        exportZip(pages, out);
      } else {
        exportNumberedJpegs(pages, out);
      }
      if (includeTxt) writeTxt(pages, out);
      ExportHandle handle = out.handle(pages.size());
      Log.i(
          TAG,
          "document export timings ms: total="
              + (SystemClock.elapsedRealtime() - start)
              + " | pages="
              + pages.size()
              + " format="
              + (jpeg ? "JPEG/" + multi : "PDF"));
      // The result is exported: the OCR is persisted with the pages if it is needed again
      for (Page p : pages) p.releaseOcr();
      return handle;
    } catch (Throwable e) {
      Log.w(TAG, "document export FAILED (" + e.getClass().getSimpleName() + ")", e);
      unexport(out.partial());
      if (e instanceof PipelineException pe) throw pe;
      throw new PipelineException(String.valueOf(e.getMessage()), Reason.OTHER);
    } finally {
      for (Page p : pages) p.releaseBitmap();
    }
  }

  /**
   * Deletes what {@link #exportDocument} created (library entries and exported files); the pages
   * stay, so the document can be exported again when it closes. Best-effort: every deletion is
   * attempted.
   *
   * @return true if every exported file is gone (one that was already gone counts as deleted);
   *     failures to delete library entries are only logged and do not matter
   */
  public boolean unexport(@NonNull ExportHandle handle) {
    for (String id : handle.libraryIds()) {
      try {
        scansRepository.deleteScan(app, id);
      } catch (Throwable t) {
        Log.w(TAG, "unexport: library", t);
      }
    }
    boolean allDeleted = true;
    for (Uri u : handle.uris()) {
      if (!deleteDocument(u)) allDeleted = false;
    }
    return allDeleted;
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
   * Warps the page with the aspect ratio chosen on the crop screen when it was captured. Mirrors
   * {@code CropFragment#warp} without its dewarp model; keep in sync.
   */
  private Bitmap warp(Bitmap source, Point[] corners, @Nullable BatchScanSettings.Aspect captured) {
    BatchScanSettings.Aspect aspect = captured != null ? captured : settings.currentAspect();
    if (aspect.original()) {
      return ImageOps.applyPerspectiveCorrectionLegacyHeuristic(source, corners);
    }
    Double ratio = aspect.ratio();
    return ImageOps.applyPerspectiveCorrection(
        source,
        corners,
        ratio != null ? ImageOps.WarpMode.FIXED_RATIO : ImageOps.WarpMode.AUTO_PROJECTIVE,
        ratio);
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

  /** Mirrors {@code OCRFragment#preferZeroRotationForVerticalText}; keep in sync. */
  @Nullable
  private static OcrRecognitionPipeline.Attempt preferZeroRotationForVerticalText(
      OcrRecognitionPipeline.Outcome outcome) {
    OcrRecognitionPipeline.Attempt best = outcome.best();
    OcrRecognitionPipeline.Attempt zero = outcome.zero();
    if (best == null || zero == null) return best;
    return VerticalTextLayoutPolicy.shouldPreferZeroRotation(
            best.extraRotation(),
            OcrRecognitionPipeline.hasContent(zero.result()),
            zero.result().words)
        ? zero
        : best;
  }

  private OCRHelper ocrHelper() {
    if (ocrHelper == null) {
      ocrHelper = new OCRHelper(app);
      // Language and "Best OCR quality", as every other OCR run of the app
      OcrBackgroundJobs.configureHelper(app, ocrHelper, BackgroundOcr.language(app));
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

  private String newBaseName() {
    return InboxExporter.buildInboxBaseName(ExportPrefsHelper.getInboxFilenameTemplate(app));
  }

  private Uri createInboxFile(String mime, String baseName, String extension)
      throws PipelineException {
    Uri target =
        InboxExporter.createFileInInbox(app, requireInboxTree(), mime, baseName, extension);
    if (target == null) throw new PipelineException("cannot create inbox file", Reason.OTHER);
    return target;
  }

  /**
   * Files and library entries created so far by one document export, so that a failure and an undo
   * clean up the same way ({@link #unexport}).
   */
  private final class ExportBuilder {
    private final List<Uri> uris = new ArrayList<>();
    private final List<String> libraryIds = new ArrayList<>();
    // Asking the document provider once per file is enough
    private final Map<Uri, String> names = new HashMap<>();

    /** Base name of a numbered series; {@code null} for a single exported file. */
    private String seriesBase;

    Uri createFile(String mime, String baseName, String extension) throws PipelineException {
      Uri uri = createInboxFile(mime, baseName, extension);
      uris.add(uri);
      return uri;
    }

    /** Indexes an exported file in the library. */
    void index(Uri uri, int pageCount, @Nullable String ocrText) {
      String baseName = baseName(uri);
      libraryIds.add(
          ScanLibraryIndexer.index(
              app, scansRepository, baseName, pageCount, uri, ocrText, baseName));
    }

    private String name(Uri uri) {
      return names.computeIfAbsent(uri, BatchScanPipeline.this::displayName);
    }

    /** The display name without its extension. */
    String baseName(Uri uri) {
      String name = name(uri);
      int dot = name.lastIndexOf('.');
      return dot > 0 ? name.substring(0, dot) : name;
    }

    /** The result of the export, named after the first exported file. */
    ExportHandle handle(int pageCount) {
      return new ExportHandle(
          List.copyOf(uris), List.copyOf(libraryIds), name(uris.get(0)), pageCount);
    }

    /** What exists so far, for {@link #unexport}. */
    ExportHandle partial() {
      return new ExportHandle(List.copyOf(uris), List.copyOf(libraryIds), "", 0);
    }
  }

  /** One page: unchanged single-page path, from the in-memory bitmap when still available. */
  private void exportSinglePage(Page page, boolean jpeg, ExportBuilder out) throws Exception {
    Bitmap bmp = page.warped;
    boolean owned = false;
    if (bmp == null) {
      bmp = decodePage(page);
      owned = true;
    }
    try {
      Uri uri =
          out.createFile(
              jpeg ? "image/jpeg" : "application/pdf", newBaseName(), jpeg ? ".jpg" : ".pdf");
      uri = writeExport(bmp, page.words(), uri, jpeg);
      out.index(uri, 1, page.ocrText());
    } finally {
      if (owned) recycle(bmp);
    }
  }

  /**
   * Several pages as one PDF. Mirrors the multi-page branch of {@code ExportFragment#createPdf}
   * (~l.1672-1735) and its {@code SessionPageSource}; changes there must be mirrored here.
   */
  private void exportPdf(List<Page> pages, ExportBuilder export) throws Exception {
    final int n = pages.size();
    PdfSettings pdf = pdfSettings(n);
    Uri target = export.createFile("application/pdf", newBaseName(), ".pdf");
    // Pages are persisted baked (rotation 0): the stored page.jpg is what the export would decode.
    PdfCreator.PageSource source =
        new PdfCreator.PageSource() {
          @Override
          public int getPageCount() {
            return n;
          }

          @Override
          public Bitmap loadBitmap(int index) {
            return decodePage(pages.get(index));
          }

          @Override
          public File storedJpeg(int index) {
            String path = pages.get(index).persisted.filePath();
            return path != null ? new File(path) : null;
          }

          @Override
          public List<RecognizedWord> loadWords(int index) {
            return pages.get(index).words();
          }
        };
    Uri out =
        PdfCreator.createSearchablePdf(
            app,
            source,
            target,
            pdf.preset().jpegQuality,
            pdf.gray(),
            pdf.bw(),
            pdf.preset().targetDpi,
            (pageIndex, total) -> {},
            pdf.pageFormat(),
            pdf.cleanup(),
            MultiColumnOcrPrefs.isEnabled(app));
    if (out == null) throw new PipelineException("export failed", Reason.OTHER);
    export.index(out, n, joinedOcr(pages));
  }

  /**
   * Several pages as one ZIP of JPEGs. Mirrors {@code ExportFragment#performJpegZipExport}
   * (~l.2137+); changes there must be mirrored here.
   */
  private void exportZip(List<Page> pages, ExportBuilder export) throws Exception {
    final int n = pages.size();
    JpegExportOptions options = jpegOptions();
    Uri target = export.createFile("application/zip", newBaseName(), ".zip");
    OutputStream os = app.getContentResolver().openOutputStream(target, "w");
    if (os == null) throw new PipelineException("cannot open ZIP output", Reason.OTHER);
    try (ZipOutputStream zos = new ZipOutputStream(os)) {
      int idx = 1;
      for (Page p : pages) {
        String name = String.format(Locale.ROOT, "page_%03d.jpg", idx);
        Bitmap bmp = decodePage(p);
        try {
          zos.putNextEntry(new ZipEntry(name));
          boolean ok = JpegExporter.exportToStream(app, bmp, options, zos);
          zos.closeEntry();
          if (!ok) throw new PipelineException("failed to encode " + name, Reason.OTHER);
        } finally {
          recycle(bmp);
        }
        idx++;
      }
      zos.finish();
      zos.flush();
    }
    export.index(target, n, joinedOcr(pages));
  }

  /** Several pages as one JPEG per page: {@code <base>_001.jpg}, {@code <base>_002.jpg}… */
  private void exportNumberedJpegs(List<Page> pages, ExportBuilder export) throws Exception {
    final String base =
        InboxExporter.chooseSeriesBaseInInbox(app, requireInboxTree(), newBaseName(), ".jpg");
    final JpegExportOptions options = jpegOptions();
    export.seriesBase = base;
    int idx = 1;
    for (Page p : pages) {
      Uri uri =
          export.createFile("image/jpeg", String.format(Locale.ROOT, "%s_%03d", base, idx), ".jpg");
      Bitmap bmp = decodePage(p);
      try {
        uri = writeJpeg(bmp, options, uri);
      } finally {
        recycle(bmp);
      }
      export.index(uri, 1, p.ocrText());
      idx++;
    }
  }

  /**
   * Adds the "export OCR as TXT" file next to the exported document, as the original's inbox export
   * does ({@code ExportFragment#startTxtExport} / {@code exportTxtToInbox}): nothing without OCR
   * text, not indexed in the library. A failure never fails the document export.
   */
  private void writeTxt(List<Page> pages, ExportBuilder export) {
    String text = joinedOcr(pages);
    if (text == null) return;
    Uri uri = null;
    try {
      String base =
          export.seriesBase != null ? export.seriesBase : export.baseName(export.uris.get(0));
      uri = export.createFile("text/plain", base, ".txt");
      try (OutputStream os = FileUtils.openOutputStreamTruncating(app.getContentResolver(), uri)) {
        if (os == null) throw new IOException("cannot open TXT output");
        os.write(text.getBytes(StandardCharsets.UTF_8));
      }
    } catch (Exception e) {
      Log.w(TAG, "TXT export failed", e);
      // Kept in the handle if it cannot be deleted now, so that unexport tries again
      if (uri != null && deleteDocument(uri)) export.uris.remove(uri);
    }
  }

  /** Full-resolution page from its persisted {@code page.jpg}; the caller recycles it. */
  private Bitmap decodePage(Page page) {
    String path = page.persisted.filePath();
    Bitmap b = path != null ? ImageDecodeUtils.decodeFull(path) : null;
    if (b == null) throw new IllegalStateException("cannot decode page " + page.scanId());
    return b;
  }

  /** Page OCR texts joined by a blank line; {@code null} when no page has text. */
  @Nullable
  private static String joinedOcr(List<Page> pages) {
    StringBuilder sb = new StringBuilder();
    for (Page p : pages) {
      String text = p.ocrText();
      if (text == null || text.isBlank()) continue;
      if (sb.length() > 0) sb.append("\n\n");
      sb.append(text);
    }
    return sb.length() > 0 ? sb.toString() : null;
  }

  private JpegExportOptions jpegOptions() {
    JpegExportOptions options = new JpegExportOptions();
    options.mode = ExportPrefsHelper.resolveJpegMode(app);
    options.forceGrayscaleJpeg = ExportPrefsHelper.isJpegOutputGrayscale(app);
    options.cleanupMode = ExportPrefsHelper.resolveCleanupMode(app);
    return options;
  }

  private Uri writeJpeg(Bitmap bmp, JpegExportOptions options, Uri target)
      throws PipelineException {
    Uri out = JpegExporter.export(app, bmp, options, target);
    if (out == null) throw new PipelineException("export failed", Reason.OTHER);
    return out;
  }

  private String displayName(Uri uri) {
    String name = FileUtils.getDisplayNameFromUri(app, uri);
    return name == null || name.isEmpty() ? "scan" : name;
  }

  /**
   * Writes the page into {@code target}. Mirrors the single-page branch of the PDF export in {@code
   * ui/export/ExportFragment} (~l.1680-1710) and {@code performJpegExport}; changes there must be
   * mirrored here.
   */
  private Uri writeExport(
      Bitmap bmp, @Nullable List<RecognizedWord> words, Uri target, boolean jpeg) throws Exception {
    if (jpeg) return writeJpeg(bmp, jpegOptions(), target);
    PdfSettings pdf = pdfSettings(1);
    Uri out =
        PdfCreator.createSearchablePdf(
            app,
            bmp,
            words != null && !words.isEmpty() ? words : null,
            target,
            pdf.preset().jpegQuality,
            pdf.gray(),
            pdf.bw(),
            pdf.preset().targetDpi,
            pdf.pageFormat(),
            pdf.cleanup(),
            MultiColumnOcrPrefs.isEnabled(app));
    if (out == null) throw new PipelineException("export failed", Reason.OTHER);
    return out;
  }

  /** The app's PDF export options. */
  private record PdfSettings(
      PdfQualityPreset preset,
      boolean gray,
      boolean bw,
      DocumentCleanupMode cleanup,
      PageFormat pageFormat) {}

  private PdfSettings pdfSettings(int pageCount) {
    PdfQualityPreset preset = ExportPrefsHelper.resolvePreset(app, pageCount);
    boolean[] grayBw =
        ExportPrefsHelper.resolveGrayAndBwFlags(
            app, preset.forceGrayscale, ExportPrefsHelper.isGrayscaleFromPdfMode(app));
    return new PdfSettings(
        preset,
        grayBw[0],
        grayBw[1],
        ExportPrefsHelper.resolveCleanupMode(app),
        ExportPrefsHelper.resolvePageFormat(app));
  }

  /**
   * @return true if the document is gone afterwards (also when it was already gone)
   */
  private boolean deleteDocument(@Nullable Uri uri) {
    if (uri == null) return true;
    try {
      if (DocumentsContract.deleteDocument(app.getContentResolver(), uri)) return true;
    } catch (Throwable t) {
      Log.w(TAG, "export delete failed", t);
    }
    // Refused or failed: fine if the file does not exist (any more)
    return isConfirmedGone(uri);
  }

  /**
   * Whether the folder's complete listing lacks the document (exported files are created directly
   * in the tree root). {@code DocumentFile#exists} would not do: it is false when the query fails
   * too.
   */
  private boolean isConfirmedGone(Uri uri) {
    try {
      String id = DocumentsContract.getDocumentId(uri);
      Uri children =
          DocumentsContract.buildChildDocumentsUriUsingTree(
              uri, DocumentsContract.getTreeDocumentId(uri));
      try (Cursor c =
          app.getContentResolver()
              .query(
                  children,
                  new String[] {DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                  null,
                  null,
                  null)) {
        if (c == null) return false;
        Bundle extras = c.getExtras();
        if (extras != null
            && (extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                || extras.getString(DocumentsContract.EXTRA_ERROR) != null)) {
          return false;
        }
        while (c.moveToNext()) {
          if (id.equals(c.getString(0))) return false;
        }
        return true;
      }
    } catch (Throwable t) {
      Log.w(TAG, "export delete: cannot check existence", t);
      return false;
    }
  }

  private static void recycle(@Nullable Bitmap b) {
    if (b != null && !b.isRecycled()) b.recycle();
  }
}
