/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.batch;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.isEnabled;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.view.MotionEvent;
import android.view.View;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.Lifecycle;
import androidx.navigation.NavController;
import androidx.navigation.NavGraph;
import androidx.navigation.NavGraphNavigator;
import androidx.navigation.fragment.FragmentNavigator;
import androidx.navigation.fragment.NavHostFragment;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;
import de.schliweb.makeacopy.HiltTestActivity;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.batch.BatchCaptureStore;
import de.schliweb.makeacopy.batch.BatchDocumentStack;
import de.schliweb.makeacopy.batch.BatchExecutor;
import de.schliweb.makeacopy.batch.BatchExportJournal;
import de.schliweb.makeacopy.batch.BatchScanSettings;
import de.schliweb.makeacopy.batch.BatchTestEnv;
import de.schliweb.makeacopy.batch.FakeInboxDocumentsProvider;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.AppDatabase;
import de.schliweb.makeacopy.data.library.ScanEntity;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ui.camera.SavedCameraZoom;
import de.schliweb.makeacopy.ui.crop.TrapezoidSelectionView;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.voice.VoiceCommand;
import de.schliweb.makeacopy.voice.VoiceCommandListener;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.awaitility.core.ThrowingRunnable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The batch screen in a real navigation host, with the real camera and a fake SAF inbox. What the
 * camera sees is unknown, so pages are cut with a fixed framing and nothing depends on the picture.
 * Voice commands are injected: the microphone is stopped as soon as the screen resumes.
 */
@RunWith(AndroidJUnit4.class)
public class BatchScanFragmentInstrumentedTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);
  private static final int HOME = View.generateViewId();

  @Rule
  public GrantPermissionRule permissions =
      GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

  private Context context;
  private BatchTestEnv env;
  private BatchScanSettings settings;
  private Set<String> formerLibraryIds;
  private File batchDir;
  private File batchAside;

  private ActivityScenario<HiltTestActivity> scenario;
  private HiltTestActivity activity;
  private NavHostFragment host;
  private ScansRepository repository;
  private boolean keepVoice;
  private final AtomicInteger destroyedScreens = new AtomicInteger();
  private final AtomicInteger openedEditors = new AtomicInteger();
  // Run once, in the main thread message of the first onResume: before the camera can be bound
  private Consumer<BatchScanFragment> onFirstResume;

  @Before
  public void setUp() throws Exception {
    context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    // Before anything is changed: a paused activity would only give timeouts
    assertTrue(
        "unlock the phone and keep the screen on",
        !context.getSystemService(KeyguardManager.class).isKeyguardLocked()
            && context.getSystemService(PowerManager.class).isInteractive());

    drainExecutor();
    isolateBatchDir();
    env = new BatchTestEnv(context);
    formerLibraryIds = libraryIds();
    env.useFakeInbox();
    settings = new BatchScanSettings(context);
  }

  @After
  public void tearDown() throws Exception {
    if (batchDir == null) return; // setUp stopped before changing anything
    try {
      try {
        closeScreen();
      } finally {
        if (env != null) {
          Set<String> added = libraryIds();
          added.removeAll(formerLibraryIds);
          if (repository != null) {
            for (String id : added) repository.deleteScan(context, id);
          }
          env.tearDown(added);
        }
      }
    } finally {
      restoreBatchDir();
    }
  }

  // ---- without a capture ----

  @Test
  public void scanWithoutInboxIsRefusedUntilOneIsChosen() {
    ExportPrefsHelper.clearInbox(context);
    launch();

    press(R.id.batch_button_scan);

    assertEquals(str(R.string.batch_need_inbox), text(R.id.batch_last));
    assertTrue(isViewEnabled(R.id.batch_button_scan));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 0));
    assertNoCaptureFile();

    env.useInbox();
    pauseAndResume();

    assertEquals("", text(R.id.batch_last));
  }

  @Test
  public void framingOfAnotherZoomIsRefused() {
    useFixedFraming(2f);
    launch();
    awaitCamera();

    command(VoiceCommand.SCAN);

    // The camera is at the default zoom, the export prefs being empty
    assertEquals(
        str(R.string.batch_framing_zoom_mismatch, zoom(2f), zoom(1f)), text(R.id.batch_last));
    assertContains(text(R.id.batch_summary), str(R.string.batch_summary_refixed));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 0));
    assertNoCaptureFile();
  }

  @Test
  public void pauseDisablesScanningUntilResumed() {
    launch();
    listening();

    command(VoiceCommand.PAUSE);

    assertContains(text(R.id.batch_status), str(R.string.batch_status_paused));
    assertFalse(isViewEnabled(R.id.batch_button_scan));
    assertFalse(isViewEnabled(R.id.batch_button_next_page));
    command(VoiceCommand.SCAN);
    assertContains(text(R.id.batch_status), str(R.string.batch_status_paused));
    assertNoCaptureFile();

    command(VoiceCommand.REPRENDS);

    assertContains(text(R.id.batch_status), str(R.string.batch_status_listening));
    assertTrue(isViewEnabled(R.id.batch_button_scan));
    assertTrue(isViewEnabled(R.id.batch_button_next_page));
  }

  @Test
  public void voiceErrorLeavesThePause() {
    launch();
    listening();
    command(VoiceCommand.PAUSE);

    onScreen(f -> f.onError("boom"));

    assertContains(text(R.id.batch_status), str(R.string.batch_voice_error, "boom"));
    assertTrue(isViewEnabled(R.id.batch_button_scan));
    assertTrue(isViewEnabled(R.id.batch_button_next_page));
  }

  @Test
  public void resumeWithoutVoiceLeavesThePause() {
    launch();
    listening();
    command(VoiceCommand.PAUSE);
    assertFalse(isViewEnabled(R.id.batch_button_scan));

    ExportPrefsHelper.clearInbox(context); // no inbox: voice is not started again
    pauseAndResume();

    assertTrue(isViewEnabled(R.id.batch_button_scan));
    assertContains(text(R.id.batch_status), str(R.string.batch_need_inbox));
  }

  @Test
  public void undoWithoutPageSaysSo() {
    launch();

    command(VoiceCommand.ANNULE);

    eventually(
        () -> assertContains(text(R.id.batch_last), str(R.string.batch_nothing_to_undo)));
  }

  @Test
  public void settingsOfferFixedFramingOnlyOnceMemorizedAndStoreTheJpegChoice() {
    context
        .getSharedPreferences("export_options", Context.MODE_PRIVATE)
        .edit()
        .putBoolean("export_as_jpeg", true)
        .commit();
    launch();

    press(R.id.batch_button_settings);
    onView(withId(R.id.batch_rb_crop_fixed))
        .inRoot(isDialog())
        .check(matches(allOf(not(isEnabled()), withText(R.string.batch_crop_fixed_unavailable))));
    onView(withId(R.id.batch_rb_multi_zip)).inRoot(isDialog()).perform(scrollTo(), click());
    onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click());

    assertEquals(BatchScanSettings.JpegMultiPage.ZIP, settings.getJpegMultiPage());
    assertContains(text(R.id.batch_summary), str(R.string.batch_summary_jpeg_zip));
  }

  @Test
  public void realVoiceListenerStartsListening() {
    assumeTrue(VoiceCommandListener.isModelBundled(context));
    keepVoice = true;
    launch();

    // The first run unpacks the model
    Awaitility.await()
        .atMost(Duration.ofSeconds(40))
        .pollInterval(Duration.ofMillis(100))
        .pollInSameThread()
        .untilAsserted(
            () ->
                assertContains(text(R.id.batch_status), str(R.string.batch_status_listening)));
  }

  // ---- recovery ----

  @Test
  public void photoOfAnEarlierProcessIsProcessedAndExportedAtStart() throws Exception {
    File photo = leftover(syntheticJpeg());
    launch();

    eventually(() -> assertContains(text(R.id.batch_last), str(R.string.batch_recovered, 1)));
    assertPdfs(1);
    assertTrue(journal().isEmpty());
    assertFalse(photo.exists());
  }

  @Test
  public void failedRecoveryExportIsRetriedAtTheNextStart() throws Exception {
    leftover(syntheticJpeg());
    env.control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "1");
    launch();

    eventually(
        () -> assertContains(text(R.id.batch_last), str(R.string.batch_recovery_failed, 1)));
    assertEquals(1, journal().size());
    assertTrue(env.inbox().isEmpty());

    closeScreen();
    env.control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "0");
    launch();

    eventually(() -> assertContains(text(R.id.batch_last), str(R.string.batch_recovered, 1)));
    closeScreen(); // whatever leaving exports is there too
    assertPdfs(1);
    assertTrue(journal().isEmpty());
  }

  @Test
  public void unreadablePhotoOfAnEarlierProcessIsKept() throws Exception {
    File photo = leftover("not an image".getBytes(StandardCharsets.UTF_8));
    launch();

    eventually(
        () ->
            assertContains(
                text(R.id.batch_last), str(R.string.batch_recovery_captures_waiting, 1)));
    assertTrue(photo.exists());
    assertTrue(env.inbox().isEmpty());
  }

  // ---- with the camera ----

  @Test
  public void scannedPageIsExportedWhenDone() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    listening();

    // In one main thread message, so the capture cannot finish in between
    AtomicReference<Boolean> enabled = new AtomicReference<>();
    onScreen(
        f -> {
          view(f, R.id.batch_button_scan).performClick();
          enabled.set(
              view(f, R.id.batch_button_scan).isEnabled()
                  || view(f, R.id.batch_button_next_page).isEnabled());
          f.onCommand(VoiceCommand.SCAN);
        });
    assertFalse("buttons during the capture", enabled.get());

    awaitPages(1);
    assertContains(text(R.id.batch_last), str(R.string.batch_page_saved, 1));
    assertTrue(env.inbox().isEmpty());
    assertEquals(1, journal().size());
    assertEquals(1, journal().get(0).size());

    press(R.id.batch_button_done);

    awaitHome();
    assertPdfs(1);
    assertTrue(journal().isEmpty());
    assertNoCaptureFile();
    Set<String> added = libraryIds();
    added.removeAll(formerLibraryIds);
    assertEquals(1, added.size());
  }

  @Test
  public void undoOfTheNextDocumentReopensThePreviousOne() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();

    command(VoiceCommand.SCAN);
    awaitPages(1);
    command(VoiceCommand.SUITE);
    awaitPages(2);
    command(VoiceCommand.SCAN);
    awaitPages(3);

    assertContains(text(R.id.batch_pages), str(R.string.batch_document_page, 2, 1));
    assertPdfs(2);

    command(VoiceCommand.ANNULE);

    awaitPages(2);
    assertContains(text(R.id.batch_last), str(R.string.batch_last_undone));
    assertContains(text(R.id.batch_pages), str(R.string.batch_document_page, 1, 2));
    assertTrue(env.inbox().isEmpty());

    command(VoiceCommand.TERMINE);

    awaitHome();
    assertPdfs(2);
  }

  @Test
  public void retakeReplacesTheLastPage() {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    command(VoiceCommand.SCAN);
    awaitPages(1);
    String former = journal().get(0).get(0);

    command(VoiceCommand.REFAIS);

    eventually(
        () -> assertContains(text(R.id.batch_last), str(R.string.batch_page_replaced, 1)));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 1));
    assertEquals(1, journal().size());
    assertEquals(1, journal().get(0).size());
    assertNotEquals(former, journal().get(0).get(0));
    assertNull(CompletedScansRegistry.get(context).findById(former));
  }

  @Test
  public void doneDuringTheCaptureLeavesAfterIt() throws Exception {
    leaveDuringCapture(f -> f.onCommand(VoiceCommand.TERMINE));
  }

  @Test
  public void backDuringTheCaptureLeavesAfterIt() throws Exception {
    leaveDuringCapture(f -> activity.getOnBackPressedDispatcher().onBackPressed());
  }

  @Test
  public void memorizedFramingComesBackToTheBatchScreen() {
    launch(); // automatic detection, no framing yet
    awaitCamera();

    press(R.id.batch_button_settings);
    onView(withId(R.id.batch_btn_memorize)).inRoot(isDialog()).perform(scrollTo(), click());

    eventually(
        () -> {
          Fragment f = current();
          assertTrue(f instanceof FramingEditorFragment && f.isResumed());
          assertTrue(onMain(() -> f.requireView().findViewById(R.id.framing_validate).isEnabled()));
        });
    // What is detected on an unknown picture may be refused: validate the default quad instead
    Fragment editor = current();
    onMain(
        () -> {
          View root = editor.requireView();
          ImageView image = root.findViewById(R.id.framing_image);
          TrapezoidSelectionView selection = root.findViewById(R.id.framing_selection);
          selection.setImageBitmapWithCorners(
              ((BitmapDrawable) image.getDrawable()).getBitmap(), null);
          return root.findViewById(R.id.framing_validate).performClick();
        });

    eventually(
        () -> {
          assertTrue(current() instanceof BatchScanFragment);
          assertContains(text(R.id.batch_last), str(R.string.batch_framing_saved));
        });
    assertNotNull(settings.getFixedCorners());
    assertEquals(BatchScanSettings.CropMode.FIXED, settings.getCropMode());
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 0));
  }

  @Test
  public void zoomedFramingEditorMovesThePhotoAndStoresTheSameCorners() {
    launch();
    awaitCamera();

    Point[] unzoomed = memorizeQuad(false);
    Point[] zoomed = memorizeQuad(true);

    for (int i = 0; i < 4; i++) {
      assertEquals(unzoomed[i].x, zoomed[i].x, 1e-6);
      assertEquals(unzoomed[i].y, zoomed[i].y, 1e-6);
    }
  }

  /** Memorizes the default quad through the editor, after a double tap zoom if asked to. */
  private Point[] memorizeQuad(boolean zoom) {
    press(R.id.batch_button_settings);
    onView(withId(R.id.batch_btn_memorize)).inRoot(isDialog()).perform(scrollTo(), click());
    eventually(
        () -> {
          Fragment f = current();
          assertTrue(f instanceof FramingEditorFragment && f.isResumed());
          assertTrue(onMain(() -> f.requireView().findViewById(R.id.framing_validate).isEnabled()));
        });
    Fragment editor = current();
    onMain(
        () -> {
          View root = editor.requireView();
          ImageView image = root.findViewById(R.id.framing_image);
          TrapezoidSelectionView selection = root.findViewById(R.id.framing_selection);
          selection.setImageBitmapWithCorners(
              ((BitmapDrawable) image.getDrawable()).getBitmap(), null);
          if (zoom) {
            doubleTap(selection, selection.getWidth() / 2f, selection.getHeight() / 2f);
          }
          return null;
        });
    if (zoom) {
      eventually(
          () ->
              onMain(
                  () -> {
                    View root = editor.requireView();
                    ImageView image = root.findViewById(R.id.framing_image);
                    TrapezoidSelectionView selection = root.findViewById(R.id.framing_selection);
                    assertFalse(selection.isViewTransformIdentity());
                    assertEquals(ImageView.ScaleType.MATRIX, image.getScaleType());
                    float[] m = new float[9];
                    image.getImageMatrix().getValues(m);
                    Bitmap bmp = ((BitmapDrawable) image.getDrawable()).getBitmap();
                    float fit =
                        Math.min(
                            image.getWidth() / (float) bmp.getWidth(),
                            image.getHeight() / (float) bmp.getHeight());
                    assertEquals(
                        fit * selection.getViewScale(), m[android.graphics.Matrix.MSCALE_X], 0.01f);
                    return null;
                  }));
    }
    onMain(() -> editor.requireView().findViewById(R.id.framing_validate).performClick());
    eventually(() -> assertTrue(current() instanceof BatchScanFragment));
    awaitCamera();
    double[][] stored = settings.getFixedCorners();
    Point[] points = new Point[4];
    for (int i = 0; i < 4; i++) points[i] = new Point(stored[i][0], stored[i][1]);
    return points;
  }

  private static void doubleTap(View view, float x, float y) {
    long t = android.os.SystemClock.uptimeMillis();
    for (int i = 0; i < 2; i++) {
      long down = t + i * 100;
      for (int[] step : new int[][] {{MotionEvent.ACTION_DOWN, 0}, {MotionEvent.ACTION_UP, 30}}) {
        MotionEvent e = MotionEvent.obtain(down, down + step[1], step[0], x, y, 0);
        view.dispatchTouchEvent(e);
        e.recycle();
      }
    }
  }

  // ---- failures ----

  @Test
  public void photoThatCannotBeCreatedIsReportedAndTheNextOneIsTaken() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    drainExecutor(); // the recovery is done with the directory
    File captures = blockCaptures();

    command(VoiceCommand.SCAN);

    assertEquals(
        str(R.string.batch_last_failed, "cannot create " + captures), text(R.id.batch_last));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 0));
    assertTrue(isViewEnabled(R.id.batch_button_scan));
    assertTrue(isViewEnabled(R.id.batch_button_next_page));
    drainExecutor();
    assertTrue(env.inbox().isEmpty());
    assertTrue(journal().isEmpty());

    assertTrue(captures.delete());
    command(VoiceCommand.SCAN);

    awaitPages(1);
    assertContains(text(R.id.batch_last), str(R.string.batch_page_saved, 1));
  }

  @Test
  public void retakeThatCannotBeCreatedKeepsThePage() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    command(VoiceCommand.SCAN);
    awaitPages(1);
    drainExecutor();
    String page = journal().get(0).get(0);
    File captures = blockCaptures();

    command(VoiceCommand.REFAIS);

    assertEquals(
        str(R.string.batch_last_failed_kept, "cannot create " + captures), text(R.id.batch_last));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 1));
    assertTrue(isViewEnabled(R.id.batch_button_scan));
    drainExecutor();
    assertEquals(List.of(List.of(page)), journal());
    assertNotNull(CompletedScansRegistry.get(context).findById(page));
  }

  @Test
  public void documentWhoseExportFailedIsExportedWhenLeaving() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    command(VoiceCommand.SCAN);
    awaitPages(1);
    env.control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "1");

    command(VoiceCommand.SCAN);

    awaitPages(2);
    // Without the reason
    assertContains(text(R.id.batch_last), str(R.string.batch_export_failed, ""));
    assertContains(text(R.id.batch_last), str(R.string.batch_page_saved, 1));
    assertTrue(env.inbox().isEmpty());
    assertEquals(2, journal().size());

    env.control(FakeInboxDocumentsProvider.FAIL_CREATE_FROM, "0");
    command(VoiceCommand.TERMINE);

    awaitHome();
    assertPdfs(1, 1);
    assertTrue(journal().isEmpty());
  }

  @Test
  public void undoAfterFailureDeletesOnlyWhenRepeated() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    command(VoiceCommand.SCAN);
    awaitPages(1);
    String page = journal().get(0).get(0);
    ExportPrefsHelper.clearInbox(context);
    command(VoiceCommand.SCAN); // refused: a failed attempt, without the camera

    command(VoiceCommand.ANNULE);

    eventually(
        () -> assertContains(text(R.id.batch_last), str(R.string.batch_undo_after_failure)));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 1));
    assertNotNull(CompletedScansRegistry.get(context).findById(page));

    command(VoiceCommand.ANNULE);

    eventually(() -> assertContains(text(R.id.batch_last), str(R.string.batch_last_undone)));
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 0));
    assertNull(CompletedScansRegistry.get(context).findById(page));
    assertTrue(journal().isEmpty());
  }

  @Test
  public void framingCaptureWithoutCameraStoresNothing() {
    Set<String> formerFiles = framingCaptureFiles();
    AtomicReference<Boolean> cameraReady = new AtomicReference<>();
    AtomicReference<Boolean> pressed = new AtomicReference<>();
    onFirstResume =
        f -> {
          cameraReady.set(f.isCameraReadyForTest());
          view(f, R.id.batch_button_settings).performClick();
          pressed.set(dialogView(R.id.batch_btn_memorize).performClick());
          dialogView(android.R.id.button1).performClick();
        };

    launch();

    assertEquals("camera ready too early", Boolean.FALSE, cameraReady.get());
    assertEquals(Boolean.TRUE, pressed.get());
    awaitCamera(); // whatever the failure left queued has run by then
    assertTrue(current() instanceof BatchScanFragment);
    assertNull(settings.getFixedCorners());
    assertContains(text(R.id.batch_pages), str(R.string.batch_pages, 0));
    assertTrue(isViewEnabled(R.id.batch_button_scan));
    assertEquals(0, openedEditors.get());
    assertNoCaptureFile();
    assertEquals(formerFiles, framingCaptureFiles());
  }

  @Test
  public void doneDuringTheFramingCaptureLeavesWithoutEditor() throws Exception {
    Set<String> formerFiles = framingCaptureFiles();
    launch();
    awaitCamera();

    onScreen(
        f -> {
          view(f, R.id.batch_button_settings).performClick();
          dialogView(R.id.batch_btn_memorize).performClick();
          f.onCommand(VoiceCommand.TERMINE);
        });

    awaitHome();
    assertEquals(0, openedEditors.get());
    assertNull(settings.getFixedCorners());
    assertTrue(env.inbox().isEmpty());
    assertEquals(formerFiles, framingCaptureFiles());
  }

  // ---- failures that may pass ----

  @Test
  public void photoOfAPassingFailureIsKeptAndExportedOnceAtTheNextStart() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    File photo = null;
    byte[] taken = null;
    try {
      CountDownLatch release = holdExecutor();
      try {
        photo = scanWhileHeld();
        taken = spoil(photo);
      } finally {
        release.countDown();
      }
      eventually(
          () -> assertContains(text(R.id.batch_last), str(R.string.batch_photo_kept)));
      drainExecutor();
      assertTrue(photo.exists());
      assertTrue(journal().isEmpty());
      closeScreen();
      assertTrue(env.inbox().isEmpty());
    } finally {
      // Readable again before anything processes it
      if (taken != null) Files.write(photo.toPath(), taken);
    }

    launch();

    eventually(() -> assertContains(text(R.id.batch_last), str(R.string.batch_recovered, 1)));
    closeScreen();
    assertPdfs(1);
    assertNoCaptureFile();
  }

  @Test
  public void retakeAfterAPassingFailureLeavesNoKeptPhoto() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    CountDownLatch release = holdExecutor();
    try {
      spoil(scanWhileHeld());
    } finally {
      release.countDown();
    }
    eventually(() -> assertContains(text(R.id.batch_last), str(R.string.batch_photo_kept)));

    command(VoiceCommand.REFAIS);

    awaitPages(1);
    drainExecutor();
    assertNoCaptureFile();
    command(VoiceCommand.TERMINE);
    awaitHome();
    assertPdfs(1);
  }

  /** The screen goes before the shot or after it: in neither case may a taken photo be lost. */
  @Test
  public void leavingAtOnceDuringACaptureLosesNoTakenPhoto() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();

    onScreen(
        f -> {
          f.onCommand(VoiceCommand.SCAN);
          host.getNavController().popBackStack();
        });

    awaitHome();
    BatchCaptureStore store = BatchCaptureStore.forFilesDir(context.getFilesDir());
    // Either nothing is left, or the capture is over and waits for the next start
    eventually(
        () ->
            assertTrue(
                "capture over", captureFiles().length == 0 || store.leftovers().size() == 1));
    if (captureFiles().length == 0) {
      assertTrue(env.inbox().isEmpty());
      return;
    }
    closeScreen();
    launch();
    eventually(() -> assertContains(text(R.id.batch_last), str(R.string.batch_recovered, 1)));
    closeScreen();
    assertPdfs(1);
  }

  @Test
  public void doneWhileStoppedExportsAtOnceAndLeavesOnceResumed() throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    command(VoiceCommand.SCAN);
    awaitPages(1);

    scenario.moveToState(Lifecycle.State.CREATED);
    command(VoiceCommand.TERMINE);

    drainExecutor();
    assertPdfs(1);
    assertEquals(0, destroyedScreens.get());
    scenario.moveToState(Lifecycle.State.RESUMED);
    awaitHome();
    assertPdfs(1);
    assertTrue(journal().isEmpty());
  }

  /** Keeps the processing thread busy until the latch is released. */
  private static CountDownLatch holdExecutor() {
    CountDownLatch release = new CountDownLatch(1);
    BatchExecutor.get()
        .execute(
            () -> {
              try {
                release.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    return release;
  }

  /** Takes a page and returns its photo, waiting in the held queue. */
  private File scanWhileHeld() {
    command(VoiceCommand.SCAN);
    eventually(() -> assertTrue("capture over", isViewEnabled(R.id.batch_button_scan)));
    File[] files = captureFiles();
    assertEquals(1, files.length);
    return files[0];
  }

  /** Makes the photo unreadable, a failure that may pass. Returns what it held. */
  private static byte[] spoil(File photo) throws IOException {
    byte[] content = Files.readAllBytes(photo.toPath());
    Files.write(photo.toPath(), "not an image".getBytes(StandardCharsets.UTF_8));
    return content;
  }

  private File[] captureFiles() {
    File[] files = new File(batchDir, "captures").listFiles((d, name) -> name.endsWith(".jpg"));
    return files == null ? new File[0] : files;
  }

  // ---- screen ----

  /** A navigation host going from an empty "home" to the batch screen, so that leaving pops. */
  private void launch() {
    scenario =
        ActivityScenario.launch(
            Intent.makeMainActivity(new ComponentName(context, HiltTestActivity.class)));
    scenario.onActivity(
        a -> {
          activity = a;
          host = new NavHostFragment();
          FragmentManager fm = a.getSupportFragmentManager();
          fm.beginTransaction()
              .replace(android.R.id.content, host)
              .setPrimaryNavigationFragment(host)
              .commitNow();
          host.getChildFragmentManager()
              .registerFragmentLifecycleCallbacks(screenCallbacks(), false);
          NavController nav = host.getNavController();
          FragmentNavigator fragments =
              nav.getNavigatorProvider().getNavigator(FragmentNavigator.class);
          NavGraph graph =
              new NavGraph(nav.getNavigatorProvider().getNavigator(NavGraphNavigator.class));
          graph.addDestination(destination(fragments, HOME, Fragment.class));
          graph.addDestination(
              destination(fragments, R.id.navigation_batch_scan, BatchScanFragment.class));
          graph.addDestination(
              destination(fragments, R.id.navigation_batch_framing, FramingEditorFragment.class));
          graph.setStartDestination(HOME);
          nav.setGraph(graph, null);
          nav.navigate(R.id.navigation_batch_scan);
        });
    eventually(
        () -> {
          Fragment f = current();
          assertTrue(f instanceof BatchScanFragment && f.isResumed());
        });
    repository = onMain(() -> ((BatchScanFragment) currentNow()).scansRepository);
  }

  private static FragmentNavigator.Destination destination(
      FragmentNavigator navigator, int id, Class<? extends Fragment> type) {
    FragmentNavigator.Destination d = navigator.createDestination();
    d.setClassName(type.getName());
    d.setId(id);
    return d;
  }

  private FragmentManager.FragmentLifecycleCallbacks screenCallbacks() {
    return new FragmentManager.FragmentLifecycleCallbacks() {
      @Override
      public void onFragmentResumed(@NonNull FragmentManager fm, @NonNull Fragment f) {
        // In the same main thread message as onResume: the microphone is never opened
        if (!(f instanceof BatchScanFragment batch)) return;
        if (!keepVoice) batch.stopVoiceForTest();
        Consumer<BatchScanFragment> once = onFirstResume;
        onFirstResume = null;
        if (once != null) once.accept(batch);
      }

      @Override
      public void onFragmentAttached(
          @NonNull FragmentManager fm, @NonNull Fragment f, @NonNull Context c) {
        if (f instanceof FramingEditorFragment) openedEditors.incrementAndGet();
      }

      @Override
      public void onFragmentDestroyed(@NonNull FragmentManager fm, @NonNull Fragment f) {
        if (f instanceof BatchScanFragment) destroyedScreens.incrementAndGet();
      }
    };
  }

  /** Closes the activity and waits for what leaving the screen still does. */
  private void closeScreen() throws Exception {
    if (scenario != null) scenario.close();
    scenario = null;
    drainExecutor();
  }

  private void pauseAndResume() {
    scenario.moveToState(Lifecycle.State.STARTED);
    scenario.moveToState(Lifecycle.State.RESUMED);
  }

  private void leaveDuringCapture(Consumer<BatchScanFragment> leave) throws Exception {
    useFixedFraming(1f);
    launch();
    awaitCamera();
    listening(); // the "loading" status would hide the others

    AtomicReference<String> status = new AtomicReference<>();
    onScreen(
        f -> {
          f.onCommand(VoiceCommand.SCAN);
          leave.accept(f);
          status.set(((TextView) view(f, R.id.batch_status)).getText().toString());
        });
    assertContains(status.get(), str(R.string.batch_status_exit_after_capture));

    awaitHome();
    assertPdfs(1);
    assertTrue(journal().isEmpty());
  }

  /** The batch screen is gone and its last tasks have run. */
  private void awaitHome() throws Exception {
    eventually(
        () -> {
          assertEquals(
              HOME,
              (int) onMain(() -> host.getNavController().getCurrentDestination().getId()));
          assertEquals(1, destroyedScreens.get());
        });
    drainExecutor();
  }

  private Fragment currentNow() {
    return host.getChildFragmentManager().getPrimaryNavigationFragment();
  }

  private Fragment current() {
    return onMain(this::currentNow);
  }

  private void onScreen(Consumer<BatchScanFragment> action) {
    onMain(
        () -> {
          action.accept((BatchScanFragment) currentNow());
          return null;
        });
  }

  private static <T> T onMain(Supplier<T> supplier) {
    AtomicReference<T> result = new AtomicReference<>();
    InstrumentationRegistry.getInstrumentation()
        .runOnMainSync(() -> result.set(supplier.get()));
    return result.get();
  }

  private static View view(Fragment f, int id) {
    return f.requireView().findViewById(id);
  }

  /** A view of the open dialog, which is in a window of its own. Main thread. */
  private static View dialogView(int id) {
    for (View root : WindowInspector.getGlobalWindowViews()) {
      View found = root.findViewById(id);
      if (found != null) return found;
    }
    throw new AssertionError("no dialog view " + id);
  }

  private void command(VoiceCommand command) {
    onScreen(f -> f.onCommand(command));
  }

  private void listening() {
    onScreen(BatchScanFragment::onListening);
  }

  private void press(int id) {
    onScreen(f -> view(f, id).performClick());
  }

  private String text(int id) {
    return onMain(() -> ((TextView) view(currentNow(), id)).getText().toString());
  }

  private boolean isViewEnabled(int id) {
    return onMain(() -> view(currentNow(), id).isEnabled());
  }

  private String str(int id, Object... args) {
    return activity.getString(id, args);
  }

  private String zoom(float ratio) {
    return str(R.string.camera_zoom_ratio, SavedCameraZoom.format(ratio));
  }

  private void awaitCamera() {
    eventually(
        () ->
            assertTrue(
                "camera bound",
                onMain(() -> ((BatchScanFragment) currentNow()).isCameraReadyForTest())));
  }

  /** Waits until the given number of pages is counted and no page is being processed. */
  private void awaitPages(int pages) {
    eventually(
        () -> {
          // A whole line, so that 1 does not match 10
          assertContains(text(R.id.batch_pages) + "\n", str(R.string.batch_pages, pages) + "\n");
          assertTrue("capture over", isViewEnabled(R.id.batch_button_scan));
        });
  }

  private static void eventually(ThrowingRunnable assertion) {
    Awaitility.await()
        .atMost(TIMEOUT)
        .pollInterval(Duration.ofMillis(50))
        .pollInSameThread()
        .untilAsserted(assertion);
  }

  private static void assertContains(String actual, String expected) {
    assertTrue("expected \"" + expected + "\" in \"" + actual + "\"", actual.contains(expected));
  }

  // ---- app state ----

  private static void drainExecutor() throws Exception {
    BatchExecutor.get().submit(() -> {}).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  /** Sets the app's batch directory aside, so that nothing pending in it is processed or lost. */
  private void isolateBatchDir() throws IOException {
    File dir = new File(context.getFilesDir(), "batch");
    File aside = new File(context.getFilesDir(), "batch.before-test");
    if (aside.exists()) { // a killed run: put the app's directory back first
      delete(dir);
      assertTrue("restore " + aside, aside.renameTo(dir));
    }
    if (dir.exists()) assertTrue("set aside " + dir, dir.renameTo(aside));
    batchDir = dir;
    batchAside = aside;
  }

  private void restoreBatchDir() throws IOException {
    delete(batchDir);
    if (batchAside.exists()) assertTrue("restore " + batchAside, batchAside.renameTo(batchDir));
  }

  private static void delete(File file) throws IOException {
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) delete(child);
    }
    Files.deleteIfExists(file.toPath());
  }

  private Set<String> libraryIds() {
    Set<String> ids = new HashSet<>();
    for (ScanEntity e : AppDatabase.getInstance(context).scansDao().getAll()) ids.add(e.id);
    return ids;
  }

  private List<List<String>> journal() {
    return BatchExportJournal.forFilesDir(context.getFilesDir()).load();
  }

  private void assertNoCaptureFile() {
    assertEquals("captures", 0, captureFiles().length);
  }

  /** Puts a file where the captures' directory goes, so that no capture can be created. */
  private File blockCaptures() throws IOException {
    File captures = new File(batchDir, "captures");
    delete(captures);
    assertTrue(batchDir.isDirectory() || batchDir.mkdirs());
    assertTrue(captures.createNewFile());
    return captures;
  }

  /** The reference captures of the framing editor still in the cache. */
  private Set<String> framingCaptureFiles() {
    String[] names =
        context
            .getCacheDir()
            .list((d, name) -> name.startsWith("batch_") && name.endsWith(".jpg"));
    return names == null ? new HashSet<>() : new HashSet<>(Arrays.asList(names));
  }

  private void useFixedFraming(float zoom) {
    Point[] corners = {
      new Point(100, 100), new Point(900, 100), new Point(900, 900), new Point(100, 900)
    };
    settings.setFixedCornersFromPixels(corners, 1000, 1000, zoom);
    settings.setCropMode(BatchScanSettings.CropMode.FIXED);
  }

  /** A "scan" photo as a process killed before processing it leaves it. */
  private File leftover(byte[] content) throws IOException {
    useFixedFraming(1f);
    BatchCaptureStore store = BatchCaptureStore.forFilesDir(context.getFilesDir());
    File photo = store.create(BatchDocumentStack.Request.SCAN, settings.currentCropSpec());
    Files.write(photo.toPath(), content);
    store.keepForRetry(photo); // no longer live, as after a process death
    return photo;
  }

  private byte[] syntheticJpeg() throws IOException {
    Bitmap bmp = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bmp);
    canvas.drawColor(Color.DKGRAY);
    Paint paint = new Paint();
    paint.setColor(Color.WHITE);
    canvas.drawRect(120, 160, 1080, 1440, paint);
    File file = File.createTempFile("synthetic", ".jpg", context.getCacheDir());
    try {
      try (FileOutputStream out = new FileOutputStream(file)) {
        assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 90, out));
      }
      return Files.readAllBytes(file.toPath());
    } finally {
      bmp.recycle();
      file.delete();
    }
  }

  // ---- inbox ----

  /** The inbox holds exactly these PDFs, given by their numbers of pages in any order. */
  private void assertPdfs(int... pages) throws IOException {
    List<Uri> files = new ArrayList<>(env.inbox().values());
    assertEquals("inbox " + files, pages.length, files.size());
    int[] found = new int[files.size()];
    for (int i = 0; i < found.length; i++) {
      try (ParcelFileDescriptor fd =
              context.getContentResolver().openFileDescriptor(files.get(i), "r");
          PdfRenderer renderer = new PdfRenderer(fd)) {
        found[i] = renderer.getPageCount();
      }
    }
    int[] expected = pages.clone();
    Arrays.sort(expected);
    Arrays.sort(found);
    assertArrayEquals("PDF pages", expected, found);
  }
}
