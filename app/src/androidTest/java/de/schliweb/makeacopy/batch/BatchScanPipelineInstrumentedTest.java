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
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.ScanEntity;
import de.schliweb.makeacopy.data.library.ScanIndexMeta;
import de.schliweb.makeacopy.data.library.ScanSearchResult;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.corners.DocQuadDetector;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.utils.geom.Point;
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
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The batch pipeline on a fake SAF inbox ({@link FakeInboxDocumentsProvider}). Pages are synthetic:
 * one colour per page, which identifies it in the exported files. Only the AUTO smoke test runs a
 * model.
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
            ExportPrefsHelper.PREFS_LOCATIONS,
            "export_options");
    registry = CompletedScansRegistry.get(context);
    formerScanIds = scanIds();

    control(FakeInboxDocumentsProvider.RESET, null);
    control(FakeInboxDocumentsProvider.GRANT, context.getPackageName());
    useInbox();

    settings = new BatchScanSettings(context);
    settings.setCropMode(BatchScanSettings.CropMode.FIXED);
    Point[] corners = new Point[4];
    for (int i = 0; i < 4; i++) corners[i] = new Point(PAGE[i][0], PAGE[i][1]);
    settings.setFixedCornersFromPixels(corners, W, H);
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
    BatchScanPipeline.Page page = pipeline.processPage(capture);

    assertFalse("capture deleted", capture.exists());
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
  public void fixedModeWithoutFramingFails() throws Exception {
    context
        .getSharedPreferences(SettingsCatalog.PREFS_VOICE_BATCH, Context.MODE_PRIVATE)
        .edit()
        .remove("fixed_corners")
        .commit();
    assertProcessingFails(capture(RED, false), BatchScanPipeline.Reason.NO_FRAMING);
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
    settings.setJpeg(true);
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
  public void threePagesJpegAsPdf() throws Exception {
    settings.setJpeg(true);
    settings.setJpegMultiPage(BatchScanSettings.JpegMultiPage.PDF);
    BatchScanPipeline.ExportHandle handle = pipeline.exportDocument(threePages());
    assertOnePdfWithThreePages(handle);
  }

  @Test
  public void threePagesJpegAsZip() throws Exception {
    settings.setJpeg(true);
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
    settings.setJpeg(true);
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
  public void failedSeriesLeavesNothingAndCanBeRetried() throws Exception {
    settings.setJpeg(true);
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

  // ---- AUTO detection ----

  @Test
  public void autoModeDetectsAPlainPage() throws Exception {
    settings.setCropMode(BatchScanSettings.CropMode.AUTO);
    DocQuadRunner runner =
        DocQuadRunner.getInstance(context, DocQuadDetector.DEFAULT_MODEL_ASSET_PATH);
    BatchScanPipeline auto = new BatchScanPipeline(context, runner, library, settings);
    List<Point[]> corners = new ArrayList<>();
    List<BatchScanPipeline.CornersSource> sources = new ArrayList<>();
    float[] scale = new float[1];
    auto.setDetectionListener(
        (preview, inPreview, source) -> {
          scale[0] = preview.getWidth() / (float) W;
          corners.add(inPreview);
          sources.add(source);
          preview.recycle();
        });
    try {
      auto.processPage(capture(Color.rgb(245, 245, 240), true));
    } finally {
      auto.close();
    }

    assertEquals(List.of(BatchScanPipeline.CornersSource.DETECTED), sources);
    for (int i = 0; i < 4; i++) {
      // within 6 % of the capture width
      assertEquals("x " + i, PAGE[i][0] * scale[0], corners.get(0)[i].x, 0.06 * W * scale[0]);
      assertEquals("y " + i, PAGE[i][1] * scale[0], corners.get(0)[i].y, 0.06 * W * scale[0]);
    }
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
    File f = newCaptureFile();
    try (FileOutputStream out = new FileOutputStream(f)) {
      bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
    }
    bmp.recycle();
    return f;
  }

  private BatchScanPipeline.Page page(int color) throws Exception {
    return pipeline.processPage(capture(color, false));
  }

  private List<BatchScanPipeline.Page> threePages() throws Exception {
    return Arrays.asList(page(RED), page(GREEN), page(BLUE));
  }

  private void assertProcessingFails(File capture, BatchScanPipeline.Reason reason) {
    BatchScanPipeline.PipelineException e =
        assertThrows(
            BatchScanPipeline.PipelineException.class, () -> pipeline.processPage(capture));
    assertEquals(reason, e.reason);
    assertFalse("capture deleted", capture.exists());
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
