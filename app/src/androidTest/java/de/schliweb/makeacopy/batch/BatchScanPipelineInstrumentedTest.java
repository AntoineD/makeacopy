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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.ScanEntity;
import de.schliweb.makeacopy.data.library.ScanIndexMeta;
import de.schliweb.makeacopy.data.library.ScanSearchResult;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.corners.DocQuadDetector;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.testutil.PdfBoxTesting;
import de.schliweb.makeacopy.ui.crop.CropAspectRatio;
import de.schliweb.makeacopy.ui.crop.CropPrefsHelper;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.utils.export.ScanPersister;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.ocr.PageOcrFiles;
import de.schliweb.makeacopy.utils.ocr.RecognizedWord;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The batch pipeline on a fake SAF inbox ({@link FakeInboxDocumentsProvider}). Pages are synthetic:
 * one colour per page, which identifies it in the exported files. Only the AUTO tests with a real
 * runner and the OCR test run a model.
 */
@RunWith(AndroidJUnit4.class)
public class BatchScanPipelineInstrumentedTest {

  private static final int RED = Color.rgb(255, 160, 160);
  private static final int GREEN = Color.rgb(160, 255, 160);
  private static final int BLUE = Color.rgb(160, 160, 255);

  private static final int W = 1200;
  private static final int H = 1600;

  /** The page inside the synthetic capture, TL TR BR BL. */
  private static final int[][] PAGE = {{150, 200}, {1050, 200}, {1050, 1400}, {150, 1400}};

  private Context context;
  private PrefsSnapshot prefs;
  private BatchScanSettings settings;
  private CompletedScansRegistry registry;
  private Set<String> formerScanIds;
  private final FakeScansRepository library = new FakeScansRepository();
  private final List<File> captures = new ArrayList<>();
  private BatchScanPipeline pipeline;

  @Before
  public void setUp() {
    context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    prefs =
        PrefsSnapshot.takeAndClear(
            context,
            SettingsCatalog.PREFS_VOICE_BATCH,
            SettingsCatalog.PREFS_CROP,
            ExportPrefsHelper.PREFS_LOCATIONS,
            "export_options");
    registry = CompletedScansRegistry.get(context);
    formerScanIds = scanIds();

    control(FakeInboxDocumentsProvider.RESET, null);
    control(FakeInboxDocumentsProvider.GRANT, context.getPackageName());
    useInbox();
    // No OCR (and no model) except in the test that asks for it
    exportOption("skip_ocr", true);

    settings = new BatchScanSettings(context);
    settings.setCropMode(BatchScanSettings.CropMode.FIXED);
    Point[] corners = new Point[4];
    for (int i = 0; i < 4; i++) corners[i] = new Point(PAGE[i][0], PAGE[i][1]);
    settings.setFixedCornersFromPixels(corners, W, H, 1f);
    // FIXED mode never touches the detector: no model is loaded
    pipeline = new BatchScanPipeline(context, null, library, settings);
  }

  @After
  public void tearDown() {
    try {
      pipeline.close();
      for (String id : scanIds()) {
        if (!formerScanIds.contains(id)) RegistryCleaner.removeEntryAndFiles(context, id);
      }
      for (String id : library.indexedIds) {
        // the library's OCR text is in scans/<id>/
        RegistryCleaner.removeEntryAndFiles(context, id);
        new File(context.getFilesDir(), "scans_covers/" + id + ".jpg").delete();
      }
      for (File f : captures) f.delete();
      control(FakeInboxDocumentsProvider.RESET, null);
    } finally {
      prefs.restore();
    }
  }

  // ---- pages ----

  @Test
  public void processPageSavesThePageWithoutExporting() throws Exception {
    File capture = capture(RED, false);
    BatchScanPipeline.Page page = process(capture);

    assertTrue("capture left to the caller", capture.exists());
    assertEquals(BatchCaptureStore.pageId(capture), page.scanId());
    assertFalse("fixed framing", page.cropGuessed());
    CompletedScan scan = registry.findById(page.scanId());
    assertNotNull(scan);
    Bitmap stored = BitmapFactory.decodeFile(scan.filePath());
    assertNotNull("page file", stored);
    assertColor(RED, stored.getPixel(stored.getWidth() / 2, stored.getHeight() / 2));
    assertEquals("warped to the framing", 0.75, stored.getWidth() / (double) stored.getHeight(), .05);
    assertTrue(inbox().isEmpty());
    assertTrue(library.entries.isEmpty());
  }

  @Test
  public void aspectRatioOfTheCropScreenIsUsed() throws Exception {
    CropPrefsHelper.setLastAspect(context, CropAspectRatio.LEGAL);
    CompletedScan scan = registry.findById(page(RED).scanId());
    assertEquals(8.5 / 14, scan.widthPx() / (double) scan.heightPx(), .01);
  }

  @Test
  public void aspectRatioOfTheCaptureIsUsedThoughChangedSince() throws Exception {
    CropPrefsHelper.setLastAspect(context, CropAspectRatio.LEGAL);
    BatchScanSettings.CropSpec crop = settings.currentCropSpec();
    CropPrefsHelper.setLastAspect(context, CropAspectRatio.AUTO);

    BatchScanPipeline.Page page = pipeline.processPage(capture(RED, false), crop);

    CompletedScan scan = registry.findById(page.scanId());
    assertEquals(8.5 / 14, scan.widthPx() / (double) scan.heightPx(), .01);
  }

  @Test
  public void fixedModeWithoutFramingFails() throws Exception {
    // The settings no longer give this, but a photo queued by an earlier version can carry it
    BatchScanSettings.CropSpec crop =
        new BatchScanSettings.CropSpec(BatchScanSettings.CropMode.FIXED, null);
    assertProcessingFails(capture(RED, false), crop, BatchScanPipeline.Reason.NO_FRAMING);
  }

  @Test
  public void unreadableCaptureFails() throws Exception {
    File garbage = newCaptureFile();
    try (FileOutputStream out = new FileOutputStream(garbage)) {
      out.write("this is not an image".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    assertProcessingFails(garbage, BatchScanPipeline.Reason.OTHER);
  }

  @Test
  public void undoPageRemovesEntryAndFiles() throws Exception {
    BatchScanPipeline.Page page = page(RED);
    File stored = new File(registry.findById(page.scanId()).filePath());
    assertTrue(stored.isFile());

    pipeline.undoPage(page);

    assertNull(registry.findById(page.scanId()));
    assertFalse(stored.exists());
    assertFalse(stored.getParentFile().exists());
  }

  // ---- export ----

  @Test
  public void singlePagePdf() throws Exception {
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page(RED)));

    Map<String, Uri> files = inbox();
    assertEquals(1, files.size());
    String name = files.keySet().iterator().next();
    assertTrue(name, name.endsWith(".pdf"));
    assertPdf(files.get(name), RED);
    assertEquals(1, handle.pageCount());
    assertEquals(name, handle.displayName());
    assertEquals(1, handle.uris().size());
    assertLibrary(handle, 1);
  }

  @Test
  public void singlePageJpeg() throws Exception {
    exportOption("export_as_jpeg", true);
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page(GREEN)));

    Map<String, Uri> files = inbox();
    assertEquals(1, files.size());
    String name = files.keySet().iterator().next();
    assertTrue(name, name.endsWith(".jpg"));
    assertJpeg(files.get(name), GREEN);
    assertEquals(1, handle.pageCount());
    assertLibrary(handle, 1);
  }

  @Test
  public void threePagesPdfKeepOrder() throws Exception {
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(threePages());
    assertOnePdfWithThreePages(handle);
  }

  @Test
  public void threePagesJpegAsZip() throws Exception {
    exportOption("export_as_jpeg", true);
    settings.setJpegMultiPage(BatchScanSettings.JpegMultiPage.ZIP);
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(threePages());

    Map<String, Uri> files = inbox();
    assertEquals(1, files.size());
    String name = files.keySet().iterator().next();
    assertTrue(name, name.endsWith(".zip"));
    List<String> entries = new ArrayList<>();
    int[] colors = {RED, GREEN, BLUE};
    try (ZipInputStream zip =
        new ZipInputStream(context.getContentResolver().openInputStream(files.get(name)))) {
      for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
        assertJpegBytes(colors[entries.size()], readAll(zip));
        entries.add(e.getName());
      }
    }
    assertEquals(List.of("page_001.jpg", "page_002.jpg", "page_003.jpg"), entries);
    assertEquals(3, handle.pageCount());
    assertLibrary(handle, 3);
  }

  @Test
  public void numberedJpegSeriesAreNeverMixed() throws Exception {
    exportOption("export_as_jpeg", true);
    BatchScanPipeline.ExportHandle first = pipeline.exportDocument(threePages());

    Map<String, Uri> files = inbox();
    List<String> firstNames = new ArrayList<>(files.keySet());
    assertEquals(3, firstNames.size());
    String base = firstNames.get(0).replace("_001.jpg", "");
    assertSeries(files, base, RED, GREEN, BLUE);
    assertEquals(firstNames.get(0), first.displayName());
    assertEquals(3, first.pageCount());
    assertEquals(3, first.libraryIds().size());
    for (int i = 0; i < 3; i++) {
      ScanIndexMeta meta = library.entries.get(first.libraryIds().get(i));
      assertEquals(1, meta.pageCount());
      assertEquals(firstNames.get(i), meta.title() + ".jpg");
      assertTrue(meta.exportPathsJson().contains(first.uris().get(i).toString()));
    }

    pipeline.exportDocument(List.of(page(BLUE), page(RED)));

    files = inbox();
    assertEquals(5, files.size());
    assertSeries(files, base, RED, GREEN, BLUE);
    assertSeries(files, base + "_2", BLUE, RED);
    assertEquals(5, library.entries.size());
  }

  @Test
  public void unexportThenExportAgain() throws Exception {
    List<BatchScanPipeline.Page> pages = threePages();
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(pages);

    assertTrue(pipeline.unexport(handle));

    assertTrue(inbox().isEmpty());
    assertTrue(library.entries.isEmpty());
    for (BatchScanPipeline.Page p : pages) assertNotNull(registry.findById(p.scanId()));
    assertOnePdfWithThreePages(pipeline.exportDocument(pages));
  }

  @Test
  public void reopenedDocumentGetsTheAddedPage() throws Exception {
    List<BatchScanPipeline.Page> pages = new ArrayList<>(List.of(page(RED)));
    BatchScanPipeline.ExportHandle first = pipeline.exportDocument(pages);
    assertEquals(1, first.pageCount());
    assertTrue(pipeline.unexport(first));

    pages.add(page(GREEN));
    BatchScanPipeline.ExportHandle second = pipeline.exportDocument(pages);

    assertEquals(2, second.pageCount());
    Map<String, Uri> files = inbox();
    assertEquals(1, files.size());
    assertPdf(files.values().iterator().next(), RED, GREEN);
    assertLibrary(second, 2);
  }

  @Test
  public void unexportReportsRefusedDeletion() throws Exception {
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page(RED)));
    control(FakeInboxDocumentsProvider.REFUSE_DELETE, "true");

    assertFalse(pipeline.unexport(handle));
    assertEquals(1, inbox().size());

    control(FakeInboxDocumentsProvider.REFUSE_DELETE, "false");
    assertTrue(pipeline.unexport(handle));
    assertTrue(inbox().isEmpty());
    // already gone counts as deleted
    assertTrue(pipeline.unexport(handle));
  }

  @Test
  public void processingACaptureAgainReplacesItsPage() throws Exception {
    File capture = capture(RED, false);
    String first = process(capture).scanId();
    int count = scanIds().size();

    assertEquals(first, process(capture).scanId());
    assertEquals(count, scanIds().size());
  }

  @Test
  public void alreadyGoneFileCountsAsDeleted() throws Exception {
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page(RED)));
    assertTrue(DocumentsContract.deleteDocument(context.getContentResolver(), handle.uris().get(0)));

    assertTrue(pipeline.unexport(handle));
  }

  @Test
  public void failedExistenceCheckCountsAsNotDeleted() throws Exception {
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page(RED)));
    control(FakeInboxDocumentsProvider.REFUSE_DELETE, "true");
    control(FakeInboxDocumentsProvider.FAIL_QUERY, "true");

    assertFalse(pipeline.unexport(handle));

    control(FakeInboxDocumentsProvider.FAIL_QUERY, "false");
    assertEquals(1, inbox().size());
  }

  @Test
  public void failedSeriesLeavesNothingAndCanBeRetried() throws Exception {
    exportOption("export_as_jpeg", true);
    List<BatchScanPipeline.Page> pages = threePages();
    control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "3");

    BatchScanPipeline.PipelineException e =
        assertThrows(
            BatchScanPipeline.PipelineException.class, () -> pipeline.exportDocument(pages));

    assertEquals(BatchScanPipeline.Reason.OTHER, e.reason);
    assertEquals("two files were written before the failure", 2, library.indexedIds.size());
    assertTrue(inbox().isEmpty());
    assertTrue(library.entries.isEmpty());
    for (BatchScanPipeline.Page p : pages) assertNotNull(registry.findById(p.scanId()));

    control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "0");
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(pages);
    Map<String, Uri> files = inbox();
    assertEquals(3, files.size());
    assertSeries(
        files, files.keySet().iterator().next().replace("_001.jpg", ""), RED, GREEN, BLUE);
    assertEquals(3, handle.uris().size());
    assertEquals(3, library.entries.size());
  }

  @Test
  public void exportWithoutInboxKeepsThePages() throws Exception {
    BatchScanPipeline.Page page = page(RED);
    ExportPrefsHelper.clearInbox(context);
    assertFalse(BatchScanPipeline.isInboxReady(context));

    assertThrows(
        BatchScanPipeline.PipelineException.class, () -> pipeline.exportDocument(List.of(page)));
    assertNotNull(registry.findById(page.scanId()));
    assertTrue(library.entries.isEmpty());

    useInbox();
    assertTrue(BatchScanPipeline.isInboxReady(context));
    pipeline.exportDocument(List.of(page));
    assertPdf(inbox().values().iterator().next(), RED);
  }

  @Test
  public void pagesRebuiltFromTheRegistryExport() throws Exception {
    List<BatchScanPipeline.Page> recovered = new ArrayList<>();
    for (BatchScanPipeline.Page p : List.of(page(GREEN), page(BLUE))) {
      p.releaseBitmap();
      recovered.add(BatchScanPipeline.Page.fromPersisted(registry.findById(p.scanId())));
    }

    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(recovered);

    assertEquals(2, handle.pageCount());
    assertPdf(inbox().values().iterator().next(), GREEN, BLUE);
  }

  @Test
  public void emptyDocumentIsRejected() {
    assertThrows(
        BatchScanPipeline.PipelineException.class, () -> pipeline.exportDocument(List.of()));
    assertTrue(inbox().isEmpty());
  }

  // ---- TXT export of the OCR text ----

  @Test
  public void txtNextToAMultiPagePdf() throws Exception {
    exportOption("include_ocr", true);
    List<BatchScanPipeline.Page> pages =
        List.of(textPage(RED, "first page é"), textPage(GREEN, "second page"));

    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(pages);

    Map<String, Uri> files = inbox();
    assertEquals(files.keySet().toString(), 2, files.size());
    String pdf = handle.displayName();
    assertTrue(pdf, pdf.endsWith(".pdf"));
    assertPdf(files.get(pdf), RED, GREEN);
    assertText("first page é\n\nsecond page", files.get(pdf.replace(".pdf", ".txt")));
    assertEquals(2, handle.uris().size());
    assertLibrary(handle, 2);

    assertTrue(pipeline.unexport(handle));
    assertTrue(inbox().isEmpty());
    assertTrue(library.entries.isEmpty());
  }

  @Test
  public void txtNextToANumberedSeries() throws Exception {
    exportOption("include_ocr", true);
    exportOption("export_as_jpeg", true);
    List<BatchScanPipeline.Page> pages = List.of(textPage(RED, "one"), textPage(BLUE, "two"));

    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(pages);

    Map<String, Uri> files = inbox();
    assertEquals(files.keySet().toString(), 3, files.size());
    assertTrue(handle.displayName(), handle.displayName().endsWith("_001.jpg"));
    String base = handle.displayName().replace("_001.jpg", "");
    assertSeries(files, base, RED, BLUE);
    assertText("one\n\ntwo", files.get(base + ".txt"));
    assertEquals(3, handle.uris().size());
    assertEquals(2, handle.libraryIds().size());

    assertTrue(pipeline.unexport(handle));
    assertTrue(inbox().isEmpty());
    assertTrue(library.entries.isEmpty());
  }

  @Test
  public void noTxtWithoutText() throws Exception {
    exportOption("include_ocr", true);

    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page(RED)));

    assertEquals(1, inbox().size());
    assertEquals(1, handle.uris().size());
  }

  @Test
  public void failedTxtKeepsTheDocument() throws Exception {
    exportOption("include_ocr", true);
    BatchScanPipeline.Page page = textPage(RED, "text");
    control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "2");

    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(List.of(page));

    assertEquals(1, inbox().size());
    assertEquals(1, handle.uris().size());
    assertPdf(inbox().values().iterator().next(), RED);
    assertLibrary(handle, 1);
  }

  // ---- OCR ----

  @Test
  public void ocrFollowsTheGlobalOption() throws Exception {
    exportOption("skip_ocr", false);
    Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bmp);
    canvas.drawColor(Color.rgb(30, 30, 30));
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setColor(Color.WHITE);
    canvas.drawRect(PAGE[0][0], PAGE[0][1], PAGE[2][0], PAGE[2][1], paint);
    paint.setColor(Color.BLACK);
    paint.setTextSize(90);
    String[] lines = {"Elephant garden", "Yellow window", "Elephant garden"};
    for (int i = 0; i < lines.length; i++) {
      canvas.drawText(lines[i], PAGE[0][0] + 80, PAGE[0][1] + 180 + i * 140, paint);
    }

    BatchScanPipeline.Page page = process(save(bmp));

    String text = page.ocrText();
    assertNotNull("recognized text", text);
    assertTrue(text, text.toLowerCase(Locale.ROOT).contains("elephant"));
    pipeline.exportDocument(List.of(page));
    assertPdf(inbox().values().iterator().next(), Color.WHITE);
  }

  // ---- OCR result read back from disk ----

  @Test
  public void exportedAgainKeepsTheTextLayer() throws Exception {
    List<BatchScanPipeline.Page> pages = new ArrayList<>();
    String[][] texts = {{"Alpha", "bravo"}, {"Charlie", "delta"}};
    int[] colors = {RED, GREEN};
    for (int i = 0; i < 2; i++) {
      String text = String.join(" ", texts[i]);
      List<RecognizedWord> words = words(texts[i]);
      // as processPage: persisted, and in memory until the first export
      pages.add(
          new BatchScanPipeline.Page(persist(colors[i], text, words), text, words, null));
    }

    BatchScanPipeline.ExportHandle first = pipeline.exportDocument(pages);
    assertPdfText(inbox().get(first.displayName()), "Alphabravo", "Charliedelta");
    assertTrue(pipeline.unexport(first));

    // the successful export released the OCR: it now comes from the persisted files
    BatchScanPipeline.ExportHandle second = pipeline.exportDocument(pages);

    assertPdf(inbox().get(second.displayName()), RED, GREEN);
    assertPdfText(inbox().get(second.displayName()), "Alphabravo", "Charliedelta");
    assertLibraryText(second, "Alpha bravo\n\nCharlie delta");
  }

  @Test
  public void recoveredPagesKeepTheTextLayer() throws Exception {
    exportOption("include_ocr", true);
    CompletedScan one = persist(RED, "Alpha bravo", words("Alpha", "bravo"));
    CompletedScan two = persist(GREEN, "Charlie delta", words("Charlie", "delta"));

    BatchScanPipeline.ExportHandle handle =
        pipeline.exportDocument(List.of(recovered(one), recovered(two)));

    Map<String, Uri> files = inbox();
    String pdf = handle.displayName();
    assertPdfText(files.get(pdf), "Alphabravo", "Charliedelta");
    assertText("Alpha bravo\n\nCharlie delta", files.get(pdf.replace(".pdf", ".txt")));
    assertLibraryText(handle, "Alpha bravo\n\nCharlie delta");
  }

  @Test
  public void plainTextIsReadBack() throws Exception {
    CompletedScan scan = persist(RED, "plain text é", null);
    assertEquals("plain", scan.ocrFormat());

    BatchScanPipeline.Page released =
        new BatchScanPipeline.Page(scan, "plain text é", null, null);
    released.releaseOcr();
    BatchScanPipeline.Page recovered = recovered(scan);

    assertEquals("plain text é", released.ocrText());
    assertEquals("plain text é", recovered.ocrText());
    assertNull(released.words());
    assertNull(recovered.words());
  }

  @Test
  public void damagedOcrFilesDoNotFailTheExport() throws Exception {
    exportOption("include_ocr", true);
    CompletedScan withWords = persist(RED, "Alpha bravo", words("Alpha", "bravo"));
    CompletedScan plain = persist(GREEN, "Charlie delta", null);
    for (CompletedScan s : List.of(withWords, plain)) {
      assertTrue(new File(PageOcrFiles.dir(context, s.id()), PageOcrFiles.TEXT_FILE).delete());
    }
    try (FileOutputStream out =
        new FileOutputStream(
            new File(PageOcrFiles.dir(context, withWords.id()), PageOcrFiles.WORDS_FILE))) {
      out.write("{not json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    BatchScanPipeline.ExportHandle handle =
        pipeline.exportDocument(List.of(recovered(withWords), recovered(plain)));

    Map<String, Uri> files = inbox();
    assertEquals("no TXT: " + files.keySet(), 1, files.size());
    assertPdf(files.get(handle.displayName()), RED, GREEN);
    assertPdfText(files.get(handle.displayName()), "", "");
    assertLibraryText(handle, null);
  }

  // ---- AUTO detection ----

  @Test
  public void autoModeDetectsAPlainPage() throws Exception {
    Detections detections = useAutoPipeline(realRunner());

    process(capture(Color.rgb(245, 245, 240), true));

    assertEquals(List.of(BatchScanPipeline.CornersSource.DETECTED), detections.sources);
    float scale = detections.scale;
    for (int i = 0; i < 4; i++) {
      // within 6 % of the capture width
      assertEquals("x " + i, PAGE[i][0] * scale, detections.corners.get(0)[i].x, 0.06 * W * scale);
      assertEquals("y " + i, PAGE[i][1] * scale, detections.corners.get(0)[i].y, 0.06 * W * scale);
    }
  }

  @Test
  public void autoModeWithoutDetectionFails() throws Exception {
    // without a runner every detection fails
    Detections detections = useAutoPipeline(null);

    assertProcessingFails(capture(RED, false), BatchScanPipeline.Reason.NO_DOCUMENT);

    assertTrue(detections.sources.isEmpty());
  }

  @Test
  public void autoModeReusesThePreviousCorners() throws Exception {
    Detections detections = useAutoPipeline(realRunner());
    assertFalse(process(capture(Color.rgb(245, 245, 240), true)).cropGuessed());

    BatchScanPipeline.Page blank;
    try {
      blank = process(uniformCapture());
    } catch (BatchScanPipeline.PipelineException e) {
      throw new AssertionError(
          "uniform capture failed with " + e.reason + " after " + detections, e);
    }

    assertEquals(
        detections.toString(),
        List.of(
            BatchScanPipeline.CornersSource.DETECTED,
            BatchScanPipeline.CornersSource.FALLBACK_PREVIOUS),
        detections.sources);
    for (int i = 0; i < 4; i++) {
      Point first = detections.corners.get(0)[i];
      Point second = detections.corners.get(1)[i];
      assertEquals("x " + i + ": " + detections, first.x, second.x, 2);
      assertEquals("y " + i + ": " + detections, first.y, second.y, 2);
    }
    assertNotNull(registry.findById(blank.scanId()));
    assertTrue(detections.toString(), blank.cropGuessed());
  }

  @Test
  public void autoModeFailsOnAUniformFirstPage() throws Exception {
    Detections detections = useAutoPipeline(realRunner());
    File capture = uniformCapture();

    try {
      process(capture);
      throw new AssertionError("a document was found on a uniform image: " + detections);
    } catch (BatchScanPipeline.PipelineException e) {
      assertEquals(detections.toString(), BatchScanPipeline.Reason.NO_DOCUMENT, e.reason);
    }
    assertTrue("capture left to the caller", capture.exists());
    assertEquals("registry unchanged", formerScanIds, scanIds());
  }

  // ---- helpers ----

  private void useInbox() {
    ExportPrefsHelper.setInboxUri(context, FakeInboxDocumentsProvider.treeUri().toString());
  }

  private void control(String method, String arg) {
    context
        .getContentResolver()
        .call(FakeInboxDocumentsProvider.AUTHORITY, method, arg, null);
  }

  private Set<String> scanIds() {
    Set<String> ids = new HashSet<>();
    for (CompletedScan s : registry.listAllOrderedByDateDesc()) ids.add(s.id());
    return ids;
  }

  private File newCaptureFile() throws IOException {
    File f = File.createTempFile("batch-test", ".jpg", context.getCacheDir());
    captures.add(f);
    return f;
  }

  /** A light page of the given colour on a dark background, optionally with lines of "text". */
  private File capture(int color, boolean text) throws IOException {
    Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bmp);
    canvas.drawColor(Color.rgb(30, 30, 30));
    Paint paint = new Paint();
    paint.setColor(color);
    canvas.drawRect(PAGE[0][0], PAGE[0][1], PAGE[2][0], PAGE[2][1], paint);
    if (text) {
      paint.setColor(Color.rgb(50, 50, 50));
      for (int y = PAGE[0][1] + 120; y < PAGE[2][1] - 120; y += 60) {
        canvas.drawRect(PAGE[0][0] + 100, y, PAGE[2][0] - 100 - y % 240, y + 16, paint);
      }
    }
    return save(bmp);
  }

  private File save(Bitmap bmp) throws IOException {
    File f = newCaptureFile();
    try (FileOutputStream out = new FileOutputStream(f)) {
      bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
    }
    bmp.recycle();
    return f;
  }

  /** Processes a capture with the crop settings in force now. */
  private BatchScanPipeline.Page process(File capture) throws BatchScanPipeline.PipelineException {
    return pipeline.processPage(capture, settings.currentCropSpec());
  }

  private BatchScanPipeline.Page page(int color) throws Exception {
    return process(capture(color, false));
  }

  /** A page with the given OCR text, without running a model. */
  private BatchScanPipeline.Page textPage(int color, String text) throws Exception {
    CompletedScan scan = registry.findById(page(color).scanId());
    return new BatchScanPipeline.Page(scan, text, null, null);
  }

  /** A page persisted as processPage does, with a given OCR result instead of a model's. */
  private CompletedScan persist(int color, String text, List<RecognizedWord> words)
      throws Exception {
    Bitmap bmp = Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888);
    bmp.eraseColor(color);
    CompletedScan inMemory =
        new CompletedScan(
            UUID.randomUUID().toString(),
            null,
            0,
            null,
            null,
            null,
            System.currentTimeMillis(),
            bmp.getWidth(),
            bmp.getHeight(),
            bmp,
            2,
            "baked",
            CompletedScan.SOURCE_CAMERA,
            CompletedScan.NO_PDF_PAGE,
            CompletedScan.STATUS_IMPORTED);
    CompletedScan persisted = ScanPersister.persist(context, inMemory, text, words);
    bmp.recycle();
    return persisted;
  }

  /** Two words on one line of a {@link #persist} page. */
  private static List<RecognizedWord> words(String... texts) {
    List<RecognizedWord> words = new ArrayList<>();
    for (int i = 0; i < texts.length; i++) {
      float left = 100 + i * 350;
      words.add(new RecognizedWord(texts[i], new RectF(left, 100, left + 280, 170), 95));
    }
    return words;
  }

  private BatchScanPipeline.Page recovered(CompletedScan scan) {
    return BatchScanPipeline.Page.fromPersisted(registry.findById(scan.id()));
  }

  /** The text layer of each PDF page, compared without whitespace. */
  private void assertPdfText(Uri uri, String... pageTexts) throws IOException {
    PdfBoxTesting.init();
    try (InputStream in = context.getContentResolver().openInputStream(uri);
        PDDocument pdf = PDDocument.load(in)) {
      assertEquals("PDF pages", pageTexts.length, pdf.getNumberOfPages());
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      for (int i = 0; i < pageTexts.length; i++) {
        stripper.setStartPage(i + 1);
        stripper.setEndPage(i + 1);
        String text = stripper.getText(pdf).replaceAll("\\s+", "");
        assertEquals("text of page " + (i + 1), pageTexts[i], text);
      }
    }
  }

  /** The OCR text the indexer stored for the one exported file; {@code null}: none. */
  private void assertLibraryText(BatchScanPipeline.ExportHandle handle, String expected)
      throws IOException {
    assertEquals(1, handle.libraryIds().size());
    File file =
        new File(context.getFilesDir(), "scans/" + handle.libraryIds().get(0) + "/text.txt");
    if (expected == null) {
      assertFalse(file.exists());
    } else {
      assertText(expected, Uri.fromFile(file));
    }
  }

  private DocQuadRunner realRunner() throws Exception {
    return DocQuadRunner.getInstance(context, DocQuadDetector.DEFAULT_MODEL_ASSET_PATH);
  }

  /** Replaces {@link #pipeline} by a fresh one in AUTO mode and records its detections. */
  private Detections useAutoPipeline(DocQuadRunner runner) {
    settings.setCropMode(BatchScanSettings.CropMode.AUTO);
    pipeline.close();
    pipeline = new BatchScanPipeline(context, runner, library, settings);
    Detections detections = new Detections();
    pipeline.setDetectionListener(
        (preview, inPreview, source) -> {
          detections.scale = preview.getWidth() / (float) W;
          detections.corners.add(inPreview);
          detections.sources.add(source);
          preview.recycle();
        });
    return detections;
  }

  private File uniformCapture() throws IOException {
    Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    bmp.eraseColor(Color.rgb(30, 30, 30));
    return save(bmp);
  }

  private void exportOption(String key, boolean value) {
    context
        .getSharedPreferences("export_options", Context.MODE_PRIVATE)
        .edit()
        .putBoolean(key, value)
        .commit();
  }

  private void assertText(String expected, Uri uri) throws IOException {
    assertNotNull("TXT file", uri);
    try (InputStream in = context.getContentResolver().openInputStream(uri)) {
      assertEquals(expected, new String(readAll(in), java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  private List<BatchScanPipeline.Page> threePages() throws Exception {
    return Arrays.asList(page(RED), page(GREEN), page(BLUE));
  }

  private void assertProcessingFails(File capture, BatchScanPipeline.Reason reason) {
    assertProcessingFails(capture, settings.currentCropSpec(), reason);
  }

  private void assertProcessingFails(
      File capture, BatchScanSettings.CropSpec crop, BatchScanPipeline.Reason reason) {
    BatchScanPipeline.PipelineException e =
        assertThrows(
            BatchScanPipeline.PipelineException.class, () -> pipeline.processPage(capture, crop));
    assertEquals(reason, e.reason);
    assertTrue("capture left to the caller", capture.exists());
    assertEquals("registry unchanged", formerScanIds, scanIds());
    assertTrue(inbox().isEmpty());
  }

  /** The inbox content, sorted by file name. */
  private Map<String, Uri> inbox() {
    Uri tree = FakeInboxDocumentsProvider.treeUri();
    Uri children =
        DocumentsContract.buildChildDocumentsUriUsingTree(tree, FakeInboxDocumentsProvider.ROOT_ID);
    Map<String, Uri> files = new TreeMap<>();
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                children,
                new String[] {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME},
                null,
                null,
                null)) {
      while (c.moveToNext()) {
        files.put(
            c.getString(1), DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)));
      }
    }
    return files;
  }

  /** One library entry for the one exported file. */
  private void assertLibrary(BatchScanPipeline.ExportHandle handle, int pageCount) {
    assertEquals(1, library.entries.size());
    assertEquals(List.copyOf(library.entries.keySet()), handle.libraryIds());
    ScanIndexMeta meta = library.entries.values().iterator().next();
    assertEquals(pageCount, meta.pageCount());
    assertTrue(meta.exportPathsJson().contains(handle.uris().get(0).toString()));
  }

  private void assertOnePdfWithThreePages(BatchScanPipeline.ExportHandle handle) throws Exception {
    Map<String, Uri> files = inbox();
    assertEquals(1, files.size());
    String name = files.keySet().iterator().next();
    assertTrue(name, name.endsWith(".pdf"));
    assertPdf(files.get(name), RED, GREEN, BLUE);
    assertEquals(3, handle.pageCount());
    assertLibrary(handle, 3);
  }

  private void assertPdf(Uri uri, int... pageColors) throws IOException {
    try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r");
        PdfRenderer renderer = new PdfRenderer(fd)) {
      assertEquals("PDF pages", pageColors.length, renderer.getPageCount());
      for (int i = 0; i < pageColors.length; i++) {
        try (PdfRenderer.Page page = renderer.openPage(i)) {
          Bitmap bmp = Bitmap.createBitmap(90, 120, Bitmap.Config.ARGB_8888);
          bmp.eraseColor(Color.WHITE);
          page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
          assertColor(pageColors[i], bmp.getPixel(45, 60));
          bmp.recycle();
        }
      }
    }
  }

  private void assertJpeg(Uri uri, int color) throws IOException {
    try (InputStream in = context.getContentResolver().openInputStream(uri)) {
      assertJpegBytes(color, readAll(in));
    }
  }

  private void assertSeries(Map<String, Uri> files, String base, int... colors)
      throws IOException {
    for (int i = 0; i < colors.length; i++) {
      String name = base + "_00" + (i + 1) + ".jpg";
      assertTrue(name + " in " + files.keySet(), files.containsKey(name));
      assertJpeg(files.get(name), colors[i]);
    }
  }

  private static void assertJpegBytes(int color, byte[] data) {
    assertTrue("JPEG signature", data.length > 2 && data[0] == (byte) 0xFF);
    assertEquals((byte) 0xD8, data[1]);
    Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
    assertNotNull("decodable JPEG", bmp);
    assertColor(color, bmp.getPixel(bmp.getWidth() / 2, bmp.getHeight() / 2));
    bmp.recycle();
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
    return out.toByteArray();
  }

  private static void assertColor(int expected, int actual) {
    String message =
        "colour " + Integer.toHexString(actual) + ", expected " + Integer.toHexString(expected);
    assertEquals(message, Color.red(expected), Color.red(actual), 40);
    assertEquals(message, Color.green(expected), Color.green(actual), 40);
    assertEquals(message, Color.blue(expected), Color.blue(actual), 40);
  }

  /** What the detection listener received. */
  private static final class Detections {
    final List<BatchScanPipeline.CornersSource> sources = new ArrayList<>();
    final List<Point[]> corners = new ArrayList<>();
    float scale;

    @Override
    public String toString() {
      StringBuilder sb = new StringBuilder("sources " + sources + ", preview corners");
      for (Point[] quad : corners) sb.append(' ').append(Arrays.toString(quad));
      return sb.toString();
    }
  }

  /** In-memory library: the live entries, and every id ever indexed. */
  private static final class FakeScansRepository implements ScansRepository {
    final Map<String, ScanIndexMeta> entries = new LinkedHashMap<>();
    final List<String> indexedIds = new ArrayList<>();

    @Override
    public void indexExportedScan(Context context, ScanIndexMeta meta) {
      entries.put(meta.id(), meta);
      indexedIds.add(meta.id());
    }

    @Override
    public void deleteScan(Context context, String id) {
      entries.remove(id);
    }

    @Override
    public void deleteScans(Context context, List<String> ids) {
      for (String id : ids) deleteScan(context, id);
    }

    @Override
    public List<ScanEntity> getAllScans(Context context) {
      return List.of();
    }

    @Override
    public List<ScanEntity> getScansForCollection(Context context, String collectionId) {
      return List.of();
    }

    @Override
    public ScanEntity getScanById(Context context, String id) {
      return null;
    }

    @Override
    public void reindexOcrText(Context context, String id) {}

    @Override
    public List<ScanSearchResult> searchOcrText(Context context, String query, int limit) {
      return List.of();
    }

    @Override
    public void updateTitle(Context context, String id, String newTitle) {}

    @Override
    public void updateExportPathsJson(Context context, String id, String exportPathsJson) {}
  }
}
