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

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.GestureDetector;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.appcompat.app.AlertDialog;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraState;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.FocusMeteringResult;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.MeteringPointFactory;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.common.util.concurrent.ListenableFuture;
import dagger.hilt.android.AndroidEntryPoint;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.batch.BatchCaptureStore;
import de.schliweb.makeacopy.batch.BatchDocumentStack;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Kind;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Request;
import de.schliweb.makeacopy.batch.BatchExecutor;
import de.schliweb.makeacopy.batch.BatchExitReport;
import de.schliweb.makeacopy.batch.BatchExportJournal;
import de.schliweb.makeacopy.batch.BatchFeedback;
import de.schliweb.makeacopy.batch.BatchScanPipeline;
import de.schliweb.makeacopy.batch.BatchScanSettings;
import de.schliweb.makeacopy.batch.BatchScanStateMachine;
import de.schliweb.makeacopy.batch.BatchSessionPages;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.camera.CameraCornersOverlay;
import de.schliweb.makeacopy.ui.camera.CameraFragment;
import de.schliweb.makeacopy.ui.camera.FocusRingView;
import de.schliweb.makeacopy.ui.camera.SavedCameraZoom;
import de.schliweb.makeacopy.ui.camera.SavedExposure;
import de.schliweb.makeacopy.ui.camera.SavedTorch;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.ui.HapticsUtils;
import de.schliweb.makeacopy.utils.ui.ScreenProtection;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import de.schliweb.makeacopy.voice.VoiceCommand;
import de.schliweb.makeacopy.voice.VoiceCommandListener;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.inject.Inject;

/**
 * Voice batch scan: phone on a stand, the user swaps the page and says "scan" (new document) or
 * "suite" (next page of the same document). A document is written to the inbox folder once it is
 * closed (next "scan" saved, or leaving the screen); see {@link BatchDocumentStack}. Capture is
 * exclusive; processing runs on a single-thread queue so the next page can be placed meanwhile.
 */
@AndroidEntryPoint
public class BatchScanFragment extends Fragment implements VoiceCommandListener.Callback {

  private static final String TAG = "BatchScanFragment";

  /** Shared with the pipeline so one logcat filter shows capture and processing timings. */
  private static final String TIMING_TAG = "BatchScanPipeline";

  private static final long FOCUS_RETRY_TIMEOUT_MS = 2000;

  /** How long the detected framing stays visible after a page's corners are resolved. */
  private static final long DETECTION_PREVIEW_MS = 1500;

  /** After this the error tone played on leaving is over. */
  private static final long TONE_RELEASE_MS = 1000;

  private static final int COLOR_DETECTED = Color.rgb(255, 102, 0); // as the crop overlay
  private static final int COLOR_FIXED = Color.rgb(0, 200, 255);
  private static final int COLOR_FALLBACK = Color.rgb(255, 255, 0);

  @Inject DocQuadRunner docQuadRunner;
  @Inject ScansRepository scansRepository;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final BatchScanStateMachine sm = new BatchScanStateMachine();
  // Fragment lifetime: queued pages keep draining (in order) while the view is rebuilt.
  private final BatchDocumentStack<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> docs =
      new BatchDocumentStack<>(); // executor thread only
  // Shared by all instances of the screen (see BatchExecutor), so work of a destroyed instance and
  // of its successor never overlaps.
  private ExecutorService executor;
  // main thread; set in onDestroy: no new work is submitted, queued tasks still run in order
  private boolean destroyed;
  // Documents not exported yet, for recovery after a process death; executor thread only.
  private BatchExportJournal journal;
  // Documents of an earlier run whose recovery export failed: kept in the journal (executor only)
  private List<List<String>> recoveryFailed = new ArrayList<>();

  // Captured pages waiting in the queue, on disk so that they survive a process death
  private BatchCaptureStore captures;
  // Photos of saved pages the journal does not have yet (it could not be written); executor only
  private final List<File> unjournaled = new ArrayList<>();
  // Photos kept for the next start that a following "refais" would make redundant; executor only
  private final List<File> keptForRetry = new ArrayList<>();
  // Problems of pages processed after the fragment was destroyed; main thread
  private final BatchExitReport leftReport = new BatchExitReport();
  // The pipeline's fallback corners as last written to the store; executor thread only
  private double[][] savedCorners;
  // Identifies this session in BatchSessionPages without keeping the fragment reachable
  private final Object sessionToken = new Object();

  private Context appCtx;
  private BatchScanSettings settings;
  private BatchScanPipeline pipeline;
  private BatchFeedback feedback;
  private VoiceCommandListener voice;
  private ImageCapture imageCapture;
  @Nullable private Camera camera; // bound camera, for tap-to-focus
  private float zoomRatio = 1f; // effective zoom of the bound camera (as chosen on camera screen)
  // Name of the destination folder for the summary line; null if none is usable
  @Nullable private String folderName;
  // Live document detection overlay (mirrors CameraFragment's analysis; always on in batch mode).
  @Nullable private LiveCornerAnalyzer liveAnalyzer;
  @Nullable private CameraCornersOverlay cornersOverlay;
  // Live analysis runs only while neither a capture nor the detection preview is active.
  private boolean capturing; // main thread
  private boolean previewShown; // main thread
  private int tapToFocusRequestId; // main thread; ignores superseded focus results
  private boolean cameraBindRequested; // main thread; one bind per view lifetime
  private boolean exitDeferred; // main thread; the screen is left once it is resumed
  // main thread; framing retake etc. waiting for the camera, run once after a successful bind
  @Nullable private Runnable onCameraReady;

  private enum VoiceState {
    STOPPED,
    LOADING,
    LISTENING
  }

  private VoiceState voiceState = VoiceState.STOPPED;

  /**
   * Status text shown when nothing else applies (need inbox, voice error); cleared on listening.
   */
  @Nullable private String statusOverride;

  // main thread; documentNumber is 0 if there is no document
  private BatchDocumentStack.Counts counts = new BatchDocumentStack.Counts(0, 0, 0);
  private String lastMessage = "";
  @Nullable private String refusal; // the last refused command's message; see clearRefusal()

  private PreviewView previewView;
  @Nullable private FocusRingView focusRing;
  private TextView statusView;
  private TextView pagesView;
  private TextView lastView;
  private TextView summaryView;
  private Button scanButton;
  private Button nextPageButton;
  @Nullable private DetectionPreviewView detectionPreview;
  @Nullable private AlertDialog settingsDialog;
  private final Runnable hideDetectionPreview =
      () -> {
        if (detectionPreview != null) detectionPreview.clear();
        previewShown = false;
        syncLiveAnalysis();
      };

  private boolean permissionsRequested; // ask at most once per fragment instance
  private ActivityResultLauncher<String[]> permissionLauncher;

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    appCtx = requireContext().getApplicationContext();
    settings = new BatchScanSettings(appCtx);
    pipeline = new BatchScanPipeline(appCtx, docQuadRunner, scansRepository, settings);
    executor = BatchExecutor.get();
    journal = BatchExportJournal.forFilesDir(appCtx.getFilesDir());
    captures = BatchCaptureStore.forFilesDir(appCtx.getFilesDir());
    // First task: nothing of this session is processed before the previous one is recovered
    executor.execute(this::recoverPendingDocuments);
    // Tied to the fragment (not the view): the editor answers while this fragment's view is gone.
    getParentFragmentManager()
        .setFragmentResultListener(
            FramingEditorFragment.RESULT_KEY,
            this,
            (key, result) ->
                onFramingResult(result.getString(FramingEditorFragment.RESULT_OUTCOME)));
    permissionLauncher =
        registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(),
            r -> {
              if (hasCameraPermission()) {
                bindCamera();
                if (hasMicPermission()) {
                  startVoiceIfReady(BatchScanPipeline.isInboxReady(requireContext()));
                } else setStatus(getString(R.string.batch_mic_denied));
              } else {
                setStatus(getString(R.string.batch_need_permissions));
              }
            });
  }

  @Nullable
  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater,
      @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    return inflater.inflate(R.layout.fragment_batch_scan, container, false);
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    previewView = view.findViewById(R.id.batch_view_finder);
    // As CameraFragment: FIT_CENTER (the live overlay mapping depends on it); a SurfaceView has its
    // own surface that FLAG_SECURE does not cover, so use COMPATIBLE when screen protection is on.
    previewView.setImplementationMode(
        isSony() || ScreenProtection.isEnabled(requireContext())
            ? PreviewView.ImplementationMode.COMPATIBLE
            : PreviewView.ImplementationMode.PERFORMANCE);
    previewView.setScaleType(PreviewView.ScaleType.FIT_CENTER);
    focusRing = view.findViewById(R.id.batch_focus_ring);
    cornersOverlay = view.findViewById(R.id.batch_corners_overlay);
    setupTapToFocus();
    statusView = view.findViewById(R.id.batch_status);
    pagesView = view.findViewById(R.id.batch_pages);
    lastView = view.findViewById(R.id.batch_last);
    summaryView = view.findViewById(R.id.batch_summary);
    scanButton = view.findViewById(R.id.batch_button_scan);
    nextPageButton = view.findViewById(R.id.batch_button_next_page);
    detectionPreview = view.findViewById(R.id.batch_detection_preview);

    voice = new VoiceCommandListener(requireContext(), this);
    feedback = new BatchFeedback(voice::pause);

    scanButton.setOnClickListener(v -> handleCommand(VoiceCommand.SCAN));
    nextPageButton.setOnClickListener(v -> handleCommand(VoiceCommand.SUITE));
    view.findViewById(R.id.batch_button_done)
        .setOnClickListener(v -> handleCommand(VoiceCommand.TERMINE));
    view.findViewById(R.id.batch_button_settings).setOnClickListener(v -> showSettings());
    setupBackHandling();
    // No toolbar on this screen: the top inset is not handled by MainActivity
    applyTopInsets(view.findViewById(R.id.batch_status_panel));
    applyBottomInsets(view.findViewById(R.id.batch_bottom_bar));
    ViewCompat.requestApplyInsets(view);

    requireActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    if (hasCameraPermission()) bindCamera();
    // The camera is usually granted already (camera screen): the microphone has to be asked for
    // here in any case, nothing else in the app does
    if (!permissionsRequested && !(hasCameraPermission() && hasMicPermission())) {
      permissionsRequested = true;
      permissionLauncher.launch(
          new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO});
    }
    updateUi();
  }

  @Override
  public void onResume() {
    super.onResume();
    if (exitDeferred) main.post(this::leaveIfDeferred); // not while resuming
    boolean inboxReady = refreshFolderName();
    if (inboxReady && getString(R.string.batch_need_inbox).equals(refusal)) clearRefusal();
    updateUi();
    pipeline.setDetectionListener(this::onCornersResolved); // preview only while visible
    if (hasCameraPermission()) {
      bindCamera();
      if (hasMicPermission()) startVoiceIfReady(inboxReady);
      else if (permissionsRequested) setStatus(getString(R.string.batch_mic_denied));
    } else if (permissionsRequested) {
      setStatus(getString(R.string.batch_need_permissions));
    }
    if (voiceState == VoiceState.STOPPED) {
      leavePause();
      updateUi();
    }
  }

  /** "reprends" cannot be heard without voice: a pause would disable the scan buttons for good. */
  private void leavePause() {
    if (sm.getState() == BatchScanStateMachine.State.PAUSED) sm.onCommand(VoiceCommand.REPRENDS);
  }

  /** Adds the system bar / cutout insets at the top and sides to the layout's own padding. */
  static void applyTopInsets(View view) {
    final int left = view.getPaddingLeft();
    final int top = view.getPaddingTop();
    final int right = view.getPaddingRight();
    final int bottom = view.getPaddingBottom();
    ViewCompat.setOnApplyWindowInsetsListener(
        view,
        (v, insets) -> {
          Insets i =
              insets.getInsets(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
          v.setPadding(left + i.left, top + i.top, right + i.right, bottom);
          return insets;
        });
  }

  /** Same handling of a bottom bar as the OCR screen. */
  static void applyBottomInsets(View bar) {
    UIUtils.applyBottomBarInsets(bar);
    ViewCompat.setOnApplyWindowInsetsListener(
        bar,
        (v, insets) -> {
          UIUtils.applyBottomBarInsets(v);
          return insets;
        });
  }

  @Override
  public void onPause() {
    pipeline.setDetectionListener(null);
    voice.stop();
    voiceState = VoiceState.STOPPED;
    super.onPause();
  }

  @Override
  public void onDestroyView() {
    requireActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    // Only view-related callbacks; posted result runnables do their bookkeeping regardless.
    main.removeCallbacks(hideDetectionPreview);
    if (detectionPreview != null) detectionPreview.clear();
    detectionPreview = null;
    if (settingsDialog != null) settingsDialog.dismiss();
    settingsDialog = null;
    pipeline.setDetectionListener(null);
    voice.shutdown();
    feedback.release();
    feedback = null;
    imageCapture = null;
    if (liveAnalyzer != null) liveAnalyzer.release();
    liveAnalyzer = null;
    cornersOverlay = null;
    capturing = false;
    previewShown = false;
    camera = null;
    focusRing = null;
    cameraBindRequested = false;
    previewView = null;
    statusView = null;
    pagesView = null;
    lastView = null;
    summaryView = null;
    scanButton = null;
    nextPageButton = null;
    super.onDestroyView();
  }

  @Override
  public void onDestroy() {
    // The posted outcomes of processed pages stay: they are reported after leaving
    pipeline.setDetectionListener(null);
    // After the already queued pages; the open document is closed and exported before the
    // pipeline (and its OCR engine) goes away. Not on pause: the user may come back.
    executor.execute(this::closeAndExportOpenDocument);
    executor.execute(pipeline::close);
    // Last: "annule" is over, only the journal protects what could not be exported
    executor.execute(() -> BatchSessionPages.release(sessionToken));
    destroyed = true;
    super.onDestroy();
  }

  // ---- camera ----

  private boolean hasCameraPermission() {
    return ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
        == PackageManager.PERMISSION_GRANTED;
  }

  /** Only voice needs the microphone; the camera and the Scan button work without it. */
  private boolean hasMicPermission() {
    return ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
        == PackageManager.PERMISSION_GRANTED;
  }

  /** Binds preview + capture to the view lifecycle once; no-op if already bound. */
  private void bindCamera() {
    if (cameraBindRequested) return;
    cameraBindRequested = true;
    final ListenableFuture<ProcessCameraProvider> future =
        ProcessCameraProvider.getInstance(requireContext());
    future.addListener(
        () -> {
          if (!isAdded() || previewView == null || !bindUseCases(future)) {
            cameraBindRequested = false; // the only reset point: allow a later retry
            return;
          }
          Runnable ready = onCameraReady;
          onCameraReady = null;
          if (ready != null) ready.run();
        },
        ContextCompat.getMainExecutor(requireContext()));
  }

  /** Main thread: binds the use cases; false if binding failed. */
  private boolean bindUseCases(ListenableFuture<ProcessCameraProvider> future) {
    try {
      ProcessCameraProvider provider = future.get();
      int rotation =
          previewView.getDisplay() != null
              ? previewView.getDisplay().getRotation()
              : Surface.ROTATION_0;
      Preview preview = buildPreview(rotation);
      preview.setSurfaceProvider(previewView.getSurfaceProvider());
      ImageCapture capture = buildImageCapture(rotation);
      ImageAnalysis analysis = buildImageAnalysis(rotation);
      // Shared ViewPort (as CameraFragment#bindUseCases): common field of view for preview,
      // analysis and capture so the live overlay lines up with what is shown.
      UseCaseGroup group =
          new UseCaseGroup.Builder()
              .setViewPort(buildSharedViewPort(rotation))
              .addUseCase(preview)
              .addUseCase(analysis)
              .addUseCase(capture)
              .build();
      SavedCameraZoom zoom = SavedCameraZoom.read(appCtx);
      Camera bound =
          provider.bindToLifecycle(getViewLifecycleOwner(), zoom.selector(provider), group);
      camera = bound;
      zoomRatio = zoom.apply(bound);
      SavedExposure.apply(appCtx, bound);
      SavedTorch.apply(requireActivity(), bound);
      // As CameraFragment: CameraX closes the camera when the app is left; zoom, exposure
      // compensation and lamp are lost
      bound
          .getCameraInfo()
          .getCameraState()
          .observe(
              getViewLifecycleOwner(),
              state -> {
                if (state.getType() != CameraState.Type.OPEN || camera != bound) return;
                zoomRatio = zoom.apply(bound);
                SavedExposure.apply(appCtx, bound);
                SavedTorch.apply(requireActivity(), bound);
                updateUi();
              });
      if (cornersOverlay != null) {
        liveAnalyzer =
            new LiveCornerAnalyzer(appCtx, docQuadRunner, previewView, cornersOverlay, main);
        liveAnalyzer.attach(analysis);
        syncLiveAnalysis();
      }
      imageCapture = capture;
      updateUi();
      return true;
    } catch (Exception e) {
      Log.e(TAG, "Camera bind failed", e);
      return false;
    }
  }

  private static boolean isSony() {
    return "sony".equalsIgnoreCase(Build.MANUFACTURER);
  }

  // Same emulator check as CameraFragment#bindWithTier.
  private static boolean isEmulator() {
    return Build.HARDWARE.contains("goldfish")
        || Build.HARDWARE.contains("ranchu")
        || Build.PRODUCT.contains("sdk")
        || Build.MODEL.contains("Emulator")
        || Build.MODEL.contains("Android SDK built for");
  }

  private static ResolutionSelector.Builder ratio43Selector() {
    return new ResolutionSelector.Builder()
        .setAspectRatioStrategy(
            new AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO));
  }

  /** Same Preview configuration as CameraFragment#bindWithTier (PERF tier). */
  @OptIn(markerClass = ExperimentalCamera2Interop.class)
  private Preview buildPreview(int rotation) {
    Preview.Builder builder =
        new Preview.Builder()
            .setResolutionSelector(ratio43Selector().build())
            .setTargetRotation(rotation);
    if (!isSony() && !isEmulator()) {
      new Camera2Interop.Extender<>(builder)
          .setCaptureRequestOption(
              android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
              new android.util.Range<>(15, 30));
    }
    return builder.build();
  }

  /** Same ImageCapture configuration as CameraFragment#bindWithTier (PERF tier). */
  @OptIn(markerClass = ExperimentalCamera2Interop.class)
  private ImageCapture buildImageCapture(int rotation) {
    ResolutionSelector.Builder rs =
        ratio43Selector()
            .setResolutionStrategy(
                new ResolutionStrategy(
                    new android.util.Size(4032, 3024),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER));
    ImageCapture.Builder builder =
        new ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(rs.build())
            .setTargetRotation(rotation)
            .setJpegQuality(98);
    if (!isSony() && !isEmulator()) {
      Camera2Interop.Extender<ImageCapture> ext = new Camera2Interop.Extender<>(builder);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
          new android.util.Range<>(15, 30));
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE,
          android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.EDGE_MODE,
          android.hardware.camera2.CaptureRequest.EDGE_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
          android.hardware.camera2.CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.SHADING_MODE,
          android.hardware.camera2.CaptureRequest.SHADING_MODE_HIGH_QUALITY);
      ext.setCaptureRequestOption(
          android.hardware.camera2.CaptureRequest.CONTROL_ENABLE_ZSL, false);
    }
    return builder.build();
  }

  /** Live-analysis use case: 4:3, 1280x960 YUV, latest frame only (as CameraFragment). */
  private ImageAnalysis buildImageAnalysis(int rotation) {
    ResolutionSelector rs =
        ratio43Selector()
            .setResolutionStrategy(
                new ResolutionStrategy(
                    new android.util.Size(1280, 960),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build();
    return new ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .setTargetRotation(rotation)
        .setResolutionSelector(rs)
        .build();
  }

  /** As CameraFragment#buildSharedViewPort. */
  private ViewPort buildSharedViewPort(int rotation) {
    try {
      if (previewView != null && previewView.getWidth() > 0 && previewView.getHeight() > 0) {
        ViewPort vp = previewView.getViewPort(rotation);
        if (vp != null) return vp;
      }
    } catch (RuntimeException e) {
      Log.w(TAG, "PreviewView.getViewPort failed, using 4:3 fallback", e);
    }
    boolean portrait =
        getResources().getConfiguration().orientation
            == android.content.res.Configuration.ORIENTATION_PORTRAIT;
    android.util.Rational ratio =
        portrait ? new android.util.Rational(3, 4) : new android.util.Rational(4, 3);
    return new ViewPort.Builder(ratio, rotation).setScaleType(ViewPort.FIT).build();
  }

  // ---- live document detection overlay (see LiveCornerAnalyzer) ----

  /**
   * Main thread: analysis runs only while neither a capture nor the detection preview is active.
   */
  private void syncLiveAnalysis() {
    if (liveAnalyzer == null) return;
    if (capturing || previewShown) liveAnalyzer.pause();
    else liveAnalyzer.resume();
  }

  // ---- tap-to-focus (mirrors CameraFragment#setupTapToFocus / startTapToFocusMetering) ----

  private void setupTapToFocus() {
    if (previewView == null) return;
    GestureDetector tapDetector =
        new GestureDetector(
            requireContext(),
            new GestureDetector.SimpleOnGestureListener() {
              @Override
              public boolean onSingleTapUp(@NonNull MotionEvent e) {
                return true;
              }
            });
    View.OnTouchListener listener =
        (v, event) -> {
          if (tapDetector.onTouchEvent(event)) {
            v.performClick();
            startTapToFocus(v, event.getX(), event.getY());
          }
          return true;
        };
    previewView.setOnTouchListener(listener);
    if (cornersOverlay != null) cornersOverlay.setOnTouchListener(listener);
  }

  private void startTapToFocus(View sourceView, float x, float y) {
    if (camera == null || previewView == null || !isAdded()) return;
    final int requestId = ++tapToFocusRequestId;
    float fx = x;
    float fy = y;
    if (sourceView != previewView) {
      // Overlay touch: map to PreviewView coordinates (as CameraFragment#startTapToFocus).
      int[] src = new int[2];
      int[] dst = new int[2];
      sourceView.getLocationOnScreen(src);
      previewView.getLocationOnScreen(dst);
      fx = src[0] + x - dst[0];
      fy = src[1] + y - dst[1];
    }
    fx = Math.max(0f, Math.min(previewView.getWidth(), fx));
    fy = Math.max(0f, Math.min(previewView.getHeight(), fy));
    try {
      MeteringPointFactory factory = previewView.getMeteringPointFactory();
      MeteringPoint afPoint =
          factory.createPoint(fx, fy, CameraFragment.TAP_TO_FOCUS_AF_POINT_SIZE);
      MeteringPoint aePoint =
          factory.createPoint(fx, fy, CameraFragment.TAP_TO_FOCUS_AE_POINT_SIZE);
      FocusMeteringAction action =
          new FocusMeteringAction.Builder(afPoint, FocusMeteringAction.FLAG_AF)
              .addPoint(aePoint, FocusMeteringAction.FLAG_AE)
              .setAutoCancelDuration(5, TimeUnit.SECONDS)
              .build();
      if (!camera.getCameraInfo().isFocusMeteringSupported(action)) {
        UIUtils.showToast(
            requireContext(), R.string.tap_to_focus_not_supported, Toast.LENGTH_SHORT);
        return;
      }
      if (focusRing != null) focusRing.showAt(fx, fy);
      HapticsUtils.vibrateOneShot(getContext(), 15L);
      ListenableFuture<FocusMeteringResult> future =
          camera.getCameraControl().startFocusAndMetering(action);
      future.addListener(
          () -> {
            if (!isAdded() || requestId != tapToFocusRequestId) return;
            try {
              boolean success = future.get().isFocusSuccessful();
              if (focusRing != null) focusRing.onFocusResult(success);
              HapticsUtils.vibrateOneShot(getContext(), success ? 20L : 40L);
            } catch (Exception e) {
              if (CameraFragment.isFocusMeteringCancellation(e)) return;
              Log.w(TAG, "Tap-to-focus failed", e);
              if (focusRing != null) focusRing.onFocusResult(false);
            }
          },
          ContextCompat.getMainExecutor(requireContext()));
    } catch (RuntimeException e) {
      Log.w(TAG, "Tap-to-focus could not be started", e);
    }
  }

  /** A picture was taken. */
  private interface Captured {
    void accept(File file, boolean exitRequested, boolean focusMissed);
  }

  /**
   * Takes one picture into a file of {@code newFile}; the caller of {@code onFile} owns (deletes)
   * the file, as does {@code onGone}, which gets a picture saved after the screen went away. Both
   * other callbacks are told whether "terminé" was heard during the capture, so that the screen is
   * left once they have dealt with it.
   */
  private void capture(
      Callable<File> newFile,
      Captured onFile,
      Consumer<File> onGone,
      BiConsumer<String, Boolean> onFail) {
    if (imageCapture == null) {
      captureFailed(appCtx.getString(R.string.batch_reason_camera_not_ready), onFail);
      return;
    }
    final long tCommand = SystemClock.elapsedRealtime();
    main.removeCallbacks(hideDetectionPreview);
    if (detectionPreview != null) detectionPreview.clear();
    final File file;
    try {
      file = newFile.call();
    } catch (Exception e) {
      captureFailed(e.getMessage(), onFail);
      return;
    }
    voice.pause(BatchFeedback.SHUTTER_MUTE_MS);
    capturing = true; // as CameraFragment#captureImage: no analysis while shooting
    previewShown = false;
    syncLiveAnalysis();
    final ImageCapture ic = imageCapture;
    // Pre-capture AF/AE/AWB lock as in CameraFragment#captureImage (no manual focus in batch), with
    // a second attempt when the focus is missed. The shot is taken whatever the outcome.
    final Camera cam = camera;
    if (cam == null || previewView == null) {
      takePicture(ic, file, onFile, onGone, onFail, tCommand, PreCaptureFocus.Outcome.NONE);
      return;
    }
    MeteringPoint center =
        previewView
            .getMeteringPointFactory()
            .createPoint(previewView.getWidth() / 2f, previewView.getHeight() / 2f);
    boolean canFocus =
        cam.getCameraInfo()
            .isFocusMeteringSupported(
                new FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AF).build());
    PreCaptureFocus.run(
        canFocus,
        () ->
            cam.getCameraControl()
                .startFocusAndMetering(CameraFragment.buildPreCaptureMeteringAction(center, false)),
        // Not on a view destroyed or use cases rebound meanwhile; takePicture then gives up
        () ->
            isAdded() && imageCapture == ic
                ? cam.getCameraControl().startFocusAndMetering(buildRetryMeteringAction(center))
                : null,
        ContextCompat.getMainExecutor(requireContext()),
        focus -> {
          // The shot comes later than the mute of the command allows for: renew it
          if (focus == PreCaptureFocus.Outcome.RETRY || focus == PreCaptureFocus.Outcome.MISSED) {
            voice.pause(BatchFeedback.SHUTTER_MUTE_MS);
          }
          takePicture(ic, file, onFile, onGone, onFail, tCommand, focus);
        });
  }

  /** As CameraFragment#buildPreCaptureMeteringAction, with more time to focus. */
  private static FocusMeteringAction buildRetryMeteringAction(MeteringPoint center) {
    return new FocusMeteringAction.Builder(
            center,
            FocusMeteringAction.FLAG_AF
                | FocusMeteringAction.FLAG_AE
                | FocusMeteringAction.FLAG_AWB)
        .setAutoCancelDuration(FOCUS_RETRY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build();
  }

  /** Every capture that yields no picture ends here. */
  private void captureFailed(@Nullable String msg, BiConsumer<String, Boolean> onFail) {
    onFail.accept(msg, sm.onCaptureFinished());
  }

  private void takePicture(
      ImageCapture ic,
      File file,
      Captured onFile,
      Consumer<File> onGone,
      BiConsumer<String, Boolean> onFail,
      long tCommand,
      PreCaptureFocus.Outcome focus) {
    if (!isAdded() || imageCapture != ic) { // view destroyed while metering
      discard(file);
      captureFailed(appCtx.getString(R.string.batch_reason_camera_not_ready), onFail);
      return;
    }
    final long tShot = SystemClock.elapsedRealtime();
    ic.takePicture(
        new ImageCapture.OutputFileOptions.Builder(file).build(),
        ContextCompat.getMainExecutor(requireContext()),
        new ImageCapture.OnImageSavedCallback() {
          @Override
          public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
            if (Log.isLoggable(TIMING_TAG, Log.INFO)) {
              long now = SystemClock.elapsedRealtime();
              Log.i(
                  TIMING_TAG,
                  "capture timings ms: command_to_shot="
                      + (tShot - tCommand)
                      + " shot_to_saved="
                      + (now - tShot)
                      + " total="
                      + (now - tCommand)
                      + " focus="
                      + focus.label);
            }
            // Short haptic tick confirms the capture, as in CameraFragment.
            HapticsUtils.vibrateOneShot(getContext(), 30L);
            capturing = false;
            syncLiveAnalysis();
            final boolean exitRequested = sm.onCaptureFinished();
            if (!isViewAlive() || !isExecutorAlive()) {
              onGone.accept(file);
              return;
            }
            if (camera != null) SavedTorch.apply(requireActivity(), camera); // keeps the wish alive
            onFile.accept(file, exitRequested, focus == PreCaptureFocus.Outcome.MISSED);
            updateUi();
          }

          @Override
          public void onError(@NonNull ImageCaptureException e) {
            Log.e(TAG, "Capture failed", e);
            capturing = false;
            syncLiveAnalysis();
            discard(file);
            captureFailed(e.getMessage(), onFail);
          }
        });
  }

  /** Executor thread: shows the resolved framing briefly over the camera preview. */
  private void onCornersResolved(
      @NonNull Bitmap preview,
      @NonNull Point[] corners,
      @NonNull BatchScanPipeline.CornersSource source) {
    main.post(
        () -> {
          if (!isViewAlive() || detectionPreview == null || !isResumed()) {
            if (!preview.isRecycled()) preview.recycle();
            return;
          }
          @ColorInt int color;
          String label;
          switch (source) {
            case FIXED -> {
              color = COLOR_FIXED;
              label = getString(R.string.batch_preview_fixed);
            }
            case FALLBACK_PREVIOUS -> {
              color = COLOR_FALLBACK;
              label = getString(R.string.batch_preview_fallback);
            }
            default -> {
              color = COLOR_DETECTED;
              label = null;
            }
          }
          main.removeCallbacks(hideDetectionPreview);
          detectionPreview.show(preview, corners, color, label);
          previewShown = true;
          syncLiveAnalysis();
          main.postDelayed(hideDetectionPreview, DETECTION_PREVIEW_MS);
        });
  }

  /** Outcome reported by the framing editor once this screen is shown again. */
  private void onFramingResult(@Nullable String outcome) {
    if (FramingEditorFragment.OUTCOME_SAVED.equals(outcome)) {
      if (feedback != null) feedback.saved();
      setLast(appCtx.getString(R.string.batch_framing_saved));
    } else if (FramingEditorFragment.OUTCOME_RETAKE.equals(outcome)) {
      // The camera is bound again after the view was recreated; capture once it is ready.
      if (imageCapture != null) memorizeFraming();
      else onCameraReady = this::memorizeFraming;
    }
  }

  /** True while the fragment has a view (UI may be touched). */
  private boolean isViewAlive() {
    return isAdded() && getView() != null && statusView != null;
  }

  /** True while work may still be submitted (fragment not destroyed). */
  private boolean isExecutorAlive() {
    return executor != null && !destroyed;
  }

  /** Deletes a capture that will not be processed (any more). */
  private void discard(File file) {
    captures.done(file);
  }

  /**
   * A request that took no page, and that the user heard fail: a failed attempt of the planned
   * kind, so that "annule" and "suite" treat it as such. The stack is owned by the executor thread.
   */
  private void recordFailedAttempt(Request request) {
    if (!isExecutorAlive()) return;
    executor.execute(
        () -> {
          if (request != Request.REFAIS) keptForRetry.clear(); // another page is meant
          docs.fail(docs.plan(request));
          syncJournal(); // a failed "scan" ends the open document
        });
  }

  private void failCapture(@Nullable String msg, Request request, boolean exitRequested) {
    recordFailedAttempt(request);
    if (!isViewAlive()) {
      UIUtils.showToast(appCtx, R.string.batch_page_not_scanned, Toast.LENGTH_LONG);
      return;
    }
    if (feedback != null) feedback.error();
    setLast(
        getString(
            request == Request.REFAIS
                ? R.string.batch_last_failed_kept
                : R.string.batch_last_failed,
            reasonOrUnknown(msg)));
    updateUi();
    if (exitRequested) exit(); // after the failure was reported
  }

  /** Failure of the framing reference capture: must not touch the batch page state. */
  private void failFramingCapture(boolean exitRequested) {
    if (!isViewAlive()) return;
    if (feedback != null) feedback.error();
    UIUtils.showToast(requireContext(), R.string.batch_framing_capture_failed, Toast.LENGTH_SHORT);
    updateUi();
    if (exitRequested) exit();
  }

  /** The state machine refused a capture (paused / already capturing). */
  private void refuseCapture() {
    if (!isViewAlive()) return;
    if (feedback != null) feedback.error();
    UIUtils.showToast(requireContext(), R.string.batch_capture_busy, Toast.LENGTH_SHORT);
  }

  // ---- voice ----

  private void startVoiceIfReady(boolean inboxReady) {
    if (!isAdded() || voiceState != VoiceState.STOPPED || !hasMicPermission()) return;
    if (!VoiceCommandListener.isModelBundled(requireContext())) {
      setStatus(getString(R.string.batch_model_missing));
      return;
    }
    if (!inboxReady) {
      setStatus(getString(R.string.batch_need_inbox));
      return;
    }
    voiceState = VoiceState.LOADING;
    statusOverride = null;
    updateUi();
    voice.start();
  }

  @Override
  public void onListening() {
    voiceState = VoiceState.LISTENING;
    statusOverride = null;
    updateUi();
  }

  @Override
  public void onError(String message) {
    voiceState = VoiceState.STOPPED;
    leavePause();
    if (isViewAlive()) {
      setStatus(getString(R.string.batch_voice_error, message));
      if (feedback != null) feedback.error();
    }
  }

  @Override
  public void onCommand(VoiceCommand command) {
    if (isAdded() && previewView != null) handleCommand(command);
  }

  @VisibleForTesting
  boolean isCameraReadyForTest() {
    return imageCapture != null;
  }

  /** So that what the microphone hears cannot influence a test. */
  @VisibleForTesting
  void stopVoiceForTest() {
    if (voice != null) voice.stop();
  }

  private void handleCommand(VoiceCommand command) {
    // The commands that take a page need somewhere to put it and a framing that still applies.
    // While paused or capturing they are ignored anyway: neither refused aloud nor a failed attempt
    if (sm.getState() == BatchScanStateMachine.State.IDLE
        && (command == VoiceCommand.SCAN
            || command == VoiceCommand.SUITE
            || command == VoiceCommand.REFAIS)) {
      Request request =
          command == VoiceCommand.SCAN
              ? Request.SCAN
              : command == VoiceCommand.SUITE ? Request.SUITE : Request.REFAIS;
      if (!BatchScanPipeline.isInboxReady(requireContext())) {
        refuse(request, getString(R.string.batch_need_inbox));
        return;
      }
      if (isFramingZoomMismatch()) {
        refuse(
            request,
            getString(
                R.string.batch_framing_zoom_mismatch,
                zoomLabel(settings.getFixedZoom()),
                zoomLabel(zoomRatio)));
        return;
      }
      clearRefusal();
    }
    BatchScanStateMachine.Action action = sm.onCommand(command);
    if (action != BatchScanStateMachine.Action.NONE
        || (command == VoiceCommand.TERMINE && sm.isExitPending())) {
      feedback.understood();
    }
    switch (action) {
      case CAPTURE:
        captureFor(Request.SCAN);
        break;
      case APPEND:
        captureFor(Request.SUITE);
        break;
      case UNDO:
        enqueueUndo();
        break;
      case REDO:
        // What "refais" means depends on the last attempt (see BatchDocumentStack#plan); a page to
        // replace is only deleted once the new one is saved.
        captureFor(Request.REFAIS);
        break;
      case EXIT:
        exit();
        break;
      default: // PAUSE, RESUME (state only) and NONE
        break;
    }
    updateUi();
  }

  /** A command that takes a page is not carried out: tells why. */
  private void refuse(Request request, String message) {
    recordFailedAttempt(request);
    feedback.error();
    // Not setStatus: while the microphone is on, the status line shows "listening" instead
    refusal = message;
    setLast(message);
  }

  /** Removes the message of a refusal that no longer applies, unless another one replaced it. */
  private void clearRefusal() {
    if (lastMessage.equals(refusal)) setLast("");
    refusal = null;
  }

  private void captureFor(Request request) {
    // As set when the command was accepted, however long the page waits in the queue
    final BatchScanSettings.CropSpec crop = settings.currentCropSpec();
    capture(
        () -> captures.create(request, crop),
        (file, exitRequested, focusMissed) -> {
          enqueueProcessing(file, request, crop, focusMissed);
          // "terminé" came during the capture: leave now that the page is queued for processing
          // (the queue keeps draining; onDestroy then closes and exports the document)
          if (exitRequested) exit();
        },
        file -> {
          captures.keepForRetry(file);
          UIUtils.showToast(appCtx, R.string.batch_photo_added_later, Toast.LENGTH_LONG);
        },
        (msg, exitRequested) -> failCapture(msg, request, exitRequested));
  }

  /**
   * Back leaves like "terminé": during a capture only once the page is queued, or it would be lost.
   * A second Back leaves at once; the photo being taken is then recovered at a later start.
   */
  private void setupBackHandling() {
    requireActivity()
        .getOnBackPressedDispatcher()
        .addCallback(
            getViewLifecycleOwner(),
            new OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                if (sm.getState() == BatchScanStateMachine.State.CAPTURING && !sm.isExitPending()) {
                  handleCommand(VoiceCommand.TERMINE);
                } else {
                  exit();
                }
              }
            });
  }

  private void exit() {
    if (!isAdded()) return;
    if (isStateSaved()) {
      // popBackStack would be ignored: leave once resumed. The document does not wait for that
      if (!exitDeferred && isExecutorAlive()) executor.execute(this::closeAndExportOpenDocument);
      exitDeferred = true;
      return;
    }
    exitDeferred = false;
    NavHostFragment.findNavController(this).popBackStack();
  }

  private void leaveIfDeferred() {
    if (exitDeferred && isResumed()) exit();
  }

  // ---- processing (single executor thread) ----

  private void enqueueProcessing(
      File file, Request request, BatchScanSettings.CropSpec crop, boolean focusMissed) {
    sm.onProcessingStarted();
    updateUi();
    if (!isExecutorAlive()) {
      sm.onProcessingFinished();
      discard(file);
      return;
    }
    final long tEnqueued = SystemClock.elapsedRealtime();
    executor.execute(
        () -> {
          if (Log.isLoggable(TIMING_TAG, Log.INFO)) {
            Log.i(TIMING_TAG, "queue wait ms: " + (SystemClock.elapsedRealtime() - tEnqueued));
          }
          // Single-threaded, ordered executor: every earlier attempt has already been recorded
          // when the request is resolved here.
          final Kind kind = docs.plan(request);
          final boolean replace = kind == Kind.REPLACE;
          if (request != Request.REFAIS) keptForRetry.clear(); // another page is meant
          String msg;
          boolean error;
          boolean committed = false;
          BatchExitReport.Problem problem = null;
          try {
            BatchScanPipeline.Page page = pipeline.processPage(file, crop);
            BatchDocumentStack.Commit<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> c =
                docs.commit(kind, page);
            committed = true;
            saveCorners();
            // The page is in the registry: it must be in the journal too, before its photo goes
            unjournaled.add(file);
            syncJournal();
            // the retake is saved: the earlier photos of this page must not add it again
            keptForRetry.forEach(captures::done);
            keptForRetry.clear();
            // pages of a document of two or more pages no longer need their in-memory bitmap
            for (BatchScanPipeline.Page p : c.demoted()) p.releaseBitmap();
            // best-effort, failures logged in undoPage
            if (c.replaced() != null) {
              dropUnjournaled(c.replaced().scanId());
              pipeline.undoPage(c.replaced());
            }
            // The previous document is complete: write it now
            // (and retry earlier closed documents whose export failed)
            String exported = c.closed() != null ? exportPending() : null;
            error = c.closed() != null && !docs.pendingExports().isEmpty();
            String saved =
                appCtx.getString(
                    replace ? R.string.batch_page_replaced : R.string.batch_page_saved,
                    c.pageNumber());
            msg = exported != null ? exported + "\n" + saved : saved;
            if (page.ocrFailed()) {
              // The page is kept, but the user is not looking at the screen: the tone tells them
              msg += "\n" + appCtx.getString(R.string.batch_page_without_text);
              error = true;
            }
            if (focusMissed) {
              msg += "\n" + appCtx.getString(R.string.batch_page_blurry);
              error = true;
            }
            if (page.cropGuessed()) {
              msg += "\n" + appCtx.getString(R.string.batch_page_crop_guessed);
              error = true;
            }
            if (page.ocrFailed() || focusMissed || page.cropGuessed()) {
              problem = BatchExitReport.Problem.TO_CHECK;
            }
          } catch (Throwable t) {
            BatchScanPipeline.Reason why = BatchScanPipeline.Reason.OTHER;
            // The pipeline has already logged its own failures
            if (t instanceof BatchScanPipeline.PipelineException e) why = e.reason;
            else Log.w(TAG, "Processing failed", t);
            docs.fail(kind);
            syncJournal();
            saveCorners();
            // A failure that may pass keeps the photo; after a commit it is handled above
            boolean kept = !committed && !why.isDefinitive();
            if (kept) {
              captures.keepForRetry(file);
              keptForRetry.add(file);
            } else if (!committed) {
              captures.done(file);
            }
            problem =
                kept ? BatchExitReport.Problem.PHOTO_KEPT : BatchExitReport.Problem.NOT_SCANNED;
            String reason =
                switch (why) {
                  case NO_DOCUMENT -> appCtx.getString(R.string.batch_last_no_document);
                  case NO_FRAMING -> appCtx.getString(R.string.batch_last_no_framing);
                  default -> reasonOrUnknown(t.getMessage());
                };
            msg =
                appCtx.getString(
                    replace ? R.string.batch_last_failed_kept : R.string.batch_last_failed, reason);
            if (kept) msg += "\n" + appCtx.getString(R.string.batch_photo_kept);
            error = true;
          }
          postState(msg, true, error);
          final BatchExitReport.Problem found = problem;
          if (found != null) {
            main.post(
                () -> {
                  if (destroyed) leftReport.add(found);
                });
          }
        });
  }

  /**
   * Keeps the fallback corners for the pages still waiting, should the process die (executor
   * thread).
   */
  private void saveCorners() {
    double[][] corners = pipeline.lastCorners();
    if (corners == null || corners == savedCorners) return;
    captures.saveCorners(corners);
    savedCorners = corners;
  }

  /**
   * Exports a closed document and records its handle (executor thread).
   *
   * @return the message to show: the export result, or the error (pages stay in the registry)
   */
  private String exportDocument(
      BatchDocumentStack.Document<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> doc) {
    try {
      BatchScanPipeline.ExportHandle h = pipeline.exportDocument(doc.pages());
      doc.setHandle(h);
      syncJournal(); // right away: keeps the window for a duplicate export small
      return h.pageCount() == 1
          ? appCtx.getString(R.string.batch_last_saved, h.displayName())
          : appCtx.getString(R.string.batch_exported, h.displayName(), h.pageCount());
    } catch (Throwable t) {
      Log.w(TAG, "Document export failed", t);
      return appCtx.getString(R.string.batch_export_failed, reasonOrUnknown(t.getMessage()));
    }
  }

  /**
   * One export attempt for each closed document still without handle, oldest first (executor
   * thread). A failure stays pending for the next close event.
   *
   * @return the export results, one line per document; {@code null} if there was none
   */
  @Nullable
  private String exportPending() {
    StringBuilder sb = new StringBuilder();
    for (BatchDocumentStack.Document<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> d :
        docs.pendingExports()) {
      String m = exportDocument(d);
      if (sb.length() > 0) sb.append('\n');
      sb.append(m);
    }
    return sb.length() == 0 ? null : sb.toString();
  }

  /**
   * Closes the open document and exports it (executor thread; "terminé" / leaving the screen), then
   * shows the result in a toast, the screen being gone.
   */
  private void closeAndExportOpenDocument() {
    docs.closeOpen();
    syncJournal();
    String msg = exportPending();
    boolean exportFailed = !docs.pendingExports().isEmpty();
    if (msg != null) Log.i(TAG, "closed document on exit: " + msg);
    // After the outcomes of all processed pages, which were posted before
    main.post(
        () -> {
          reportLeftBehind(exportFailed);
          if (msg != null) UIUtils.showToast(appCtx, msg, Toast.LENGTH_LONG);
        });
  }

  /**
   * Main thread: tells about the pages with a problem processed after the screen was left, in a
   * toast of its own (a toast is cut at two lines), and sounds the error tone.
   */
  private void reportLeftBehind(boolean exportFailed) {
    List<String> parts = new ArrayList<>();
    for (BatchExitReport.Problem p : BatchExitReport.Problem.values()) {
      int n = leftReport.take(p);
      if (n == 0) continue;
      int text =
          switch (p) {
            case NOT_SCANNED -> R.string.batch_left_not_scanned;
            case PHOTO_KEPT -> R.string.batch_left_kept;
            case TO_CHECK -> R.string.batch_left_to_check;
          };
      parts.add(appCtx.getString(text, n));
    }
    if (parts.isEmpty() && !exportFailed) return;
    if (!parts.isEmpty()) {
      UIUtils.showToast(appCtx, String.join(" · ", parts), Toast.LENGTH_LONG);
    }
    // The screen's own feedback is released with its view
    BatchFeedback tone = new BatchFeedback(null);
    tone.error();
    main.postDelayed(tone::release, TONE_RELEASE_MS);
  }

  /**
   * Rewrites the recovery journal: the documents of an earlier run still to recover, then the
   * documents of this session not exported; records the open document and protects the pages of the
   * session from automatic cleanup (executor thread). Once written, the photos that waited for it
   * are deleted.
   */
  private void syncJournal() {
    List<List<String>> all = new ArrayList<>(recoveryFailed);
    for (BatchDocumentStack.Document<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> d :
        docs.unexportedDocuments()) {
      all.add(scanIds(d));
    }
    boolean saved = journal.save(all);
    BatchScanPipeline.Page open = docs.appendTargetLastPage();
    journal.saveOpenPage(open == null ? null : open.scanId());
    List<String> session = new ArrayList<>();
    for (BatchDocumentStack.Document<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> d :
        docs.documents()) {
      session.addAll(scanIds(d));
    }
    BatchSessionPages.protect(sessionToken, session);
    if (saved) {
      unjournaled.forEach(captures::done);
      unjournaled.clear();
    }
  }

  /** A page deleted on purpose takes its photo along, should it still wait for the journal. */
  private void dropUnjournaled(String scanId) {
    unjournaled.removeIf(
        photo -> {
          boolean gone = BatchCaptureStore.pageId(photo).equals(scanId);
          if (gone) captures.done(photo);
          return gone;
        });
  }

  private static List<String> scanIds(
      BatchDocumentStack.Document<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> doc) {
    List<String> ids = new ArrayList<>();
    for (BatchScanPipeline.Page p : doc.pages()) ids.add(p.scanId());
    return ids;
  }

  /**
   * Processes the captures an earlier process did not get to, and adds them to the journal's
   * documents (executor thread, registry readable).
   */
  private BatchCaptureStore.Replay replayLeftovers(List<List<String>> pending) {
    // Its own pipeline: the corners of old pages must not become this session's fallback
    BatchScanPipeline replayer =
        new BatchScanPipeline(appCtx, docQuadRunner, scansRepository, settings);
    try {
      return captures.replay(
          pending,
          journal.loadOpenPage(),
          (entry, fallback) -> {
            replayer.seedCorners(fallback);
            try {
              BatchScanPipeline.Page page = replayer.processPage(entry.photo(), entry.crop());
              page.releaseBitmap();
              return new BatchCaptureStore.Result(page.scanId(), false, replayer.lastCorners());
            } catch (BatchScanPipeline.PipelineException e) {
              Log.w(TAG, "Leftover capture failed", e);
              return new BatchCaptureStore.Result(
                  null, e.reason.isDefinitive(), replayer.lastCorners());
            }
          },
          id -> RegistryCleaner.removeEntryAndFiles(appCtx, id),
          (documents, openPage) -> {
            if (!journal.save(documents)) return false;
            journal.saveOpenPage(openPage);
            return true;
          });
    } finally {
      replayer.close();
    }
  }

  /**
   * Processes the captures and exports the documents an earlier run left behind (executor thread,
   * first task). They are not put in this session's stack ("annule" cannot touch them); the failed
   * ones stay in the journal for the next start.
   */
  private void recoverPendingDocuments() {
    List<List<String>> pending = journal.load();
    CompletedScansRegistry registry = CompletedScansRegistry.get(appCtx);
    int lost = 0;
    int waiting;
    // An unreadable registry cannot take new pages: the captures wait for a later start
    if (registry.isReadable()) {
      BatchCaptureStore.Replay replay = replayLeftovers(pending);
      pending = replay.documents();
      lost = replay.lost();
      waiting = replay.waiting();
    } else {
      waiting = captures.defer(pending);
    }
    // Waiting captures have their own copy now; this session starts without a fallback
    captures.clearCorners();
    if (pending.isEmpty() && lost == 0 && waiting == 0) return;
    // Registry unreadable or damaged: a page it does not list is unknown, not gone. Such documents
    // stay in the journal for a later start.
    final List<List<String>> unknown =
        registry.isTrustworthy()
            ? List.of()
            : BatchExportJournal.withUnknownPages(pending, id -> registry.findById(id) != null);
    List<List<String>> todo = new ArrayList<>(pending);
    todo.removeAll(unknown);
    // Keeps these in the journal, with the unknown ones
    Consumer<List<List<String>>> keep =
        stillPending -> {
          recoveryFailed = new ArrayList<>(unknown);
          recoveryFailed.addAll(stillPending);
          syncJournal();
        };
    BatchExportJournal.Recovery r =
        BatchExportJournal.<BatchScanPipeline.Page>recover(
            todo,
            id -> {
              CompletedScan scan = registry.findById(id);
              // Without its image the page is gone too: it would make every export of the
              // document fail, at each start
              return scan == null || !hasImage(scan)
                  ? null
                  : BatchScanPipeline.Page.fromPersisted(scan);
            },
            pages -> {
              try {
                pipeline.exportDocument(pages);
                return true;
              } catch (Throwable t) {
                Log.w(TAG, "Recovery export failed", t);
                return false;
              }
            },
            // After each document: a kill mid-recovery must not export a document twice
            keep);
    keep.accept(r.remaining());
    final int missing = r.missing() + lost;
    // Documents held back because of unknown pages are not exported either
    final int failed = r.failed() + unknown.size();
    if (r.recovered() == 0 && failed == 0 && missing == 0 && waiting == 0) return;
    List<String> lines = new ArrayList<>();
    if (r.recovered() > 0) {
      lines.add(appCtx.getString(R.string.batch_recovered, r.recovered()));
    }
    if (failed > 0) {
      lines.add(appCtx.getString(R.string.batch_recovery_failed, failed));
    }
    if (missing > 0) {
      lines.add(appCtx.getString(R.string.batch_recovery_pages_missing, missing));
    }
    if (waiting > 0) {
      lines.add(appCtx.getString(R.string.batch_recovery_captures_waiting, waiting));
    }
    Log.i(TAG, "recovery: " + String.join("\n", lines));
    postState(String.join("\n", lines), false, failed > 0 || missing > 0 || waiting > 0);
  }

  private static boolean hasImage(CompletedScan scan) {
    return scan.filePath() != null && new File(scan.filePath()).isFile();
  }

  private String reasonOrUnknown(@Nullable String reason) {
    return reason == null || reason.isBlank()
        ? appCtx.getString(R.string.batch_reason_unknown)
        : reason;
  }

  private void enqueueUndo() {
    executor.execute(
        () -> {
          String msg;
          boolean error = false;
          keptForRetry.clear(); // a later "refais" may be about another page
          BatchDocumentStack.Undo<BatchScanPipeline.Page, BatchScanPipeline.ExportHandle> u =
              docs.undo();
          switch (u.kind()) {
            case NOTHING:
              msg = appCtx.getString(R.string.batch_nothing_to_undo);
              break;
            case ARMED:
              // Last attempt failed: the last page is an older good one the user did not ask to
              // delete. Nothing deleted; a second "annule" then removes it.
              msg = appCtx.getString(R.string.batch_undo_after_failure);
              break;
            default:
              // Before any file is deleted: a kill in between must neither lose the reopened
              // document nor report the deleted page as missing
              syncJournal();
              dropUnjournaled(u.removed().scanId());
              pipeline.undoPage(u.removed());
              // The previous document is open again: its export is redone when it closes
              boolean deleted = u.reopenedHandle() == null || pipeline.unexport(u.reopenedHandle());
              msg = appCtx.getString(R.string.batch_last_undone);
              if (!deleted) {
                // The old file stays in the inbox: the re-export will make a duplicate
                msg +=
                    "\n"
                        + appCtx.getString(
                            R.string.batch_unexport_failed, u.reopenedHandle().displayName());
                error = true;
              }
              break;
          }
          postState(msg, false, error);
        });
  }

  /**
   * Posts the outcome of an executor task to the main thread: counters, message, tone and, for a
   * processed page, the end of its processing. A processed page without error gets the "saved"
   * tone.
   */
  private void postState(String msg, boolean pageProcessed, boolean error) {
    final BatchDocumentStack.Counts snapshot = docs.snapshot();
    main.post(
        () -> {
          // Bookkeeping regardless of the view; only the UI part is guarded.
          if (pageProcessed) sm.onProcessingFinished();
          counts = snapshot;
          lastMessage = msg;
          if (!isViewAlive()) return;
          if (feedback != null) {
            if (error) feedback.error();
            else if (pageProcessed) feedback.saved();
          }
          updateUi();
        });
  }

  // ---- UI ----

  private void setStatus(String s) {
    statusOverride = s;
    updateUi();
  }

  private void setLast(String s) {
    lastMessage = s;
    if (lastView != null) lastView.setText(s);
  }

  private void updateUi() {
    if (statusView == null || !isAdded()) return;
    String status;
    if (voiceState == VoiceState.LOADING) {
      status = getString(R.string.batch_status_loading);
    } else if (sm.getState() == BatchScanStateMachine.State.CAPTURING) {
      status =
          getString(
              sm.isExitPending()
                  ? R.string.batch_status_exit_after_capture
                  : R.string.batch_status_capturing);
    } else if (sm.getState() == BatchScanStateMachine.State.PAUSED) {
      status = getString(R.string.batch_status_paused);
    } else if (voiceState == VoiceState.LISTENING) {
      status = getString(R.string.batch_status_listening);
    } else {
      status = statusOverride != null ? statusOverride : "";
    }
    if (sm.getPending() > 0) {
      status = status + "\n" + getString(R.string.batch_status_processing, sm.getPending());
    }
    statusView.setText(status);
    String pages = getString(R.string.batch_pages, counts.totalPages());
    if (counts.documentNumber() > 0) {
      pages +=
          "\n"
              + getString(
                  R.string.batch_document_page, counts.documentNumber(), counts.currentPageCount());
    }
    pagesView.setText(pages);
    setLast(lastMessage);
    summaryView.setText(summary());
    boolean idle = sm.getState() == BatchScanStateMachine.State.IDLE;
    scanButton.setEnabled(idle);
    nextPageButton.setEnabled(idle);
  }

  // ---- settings ----

  private void showSettings() {
    View v = getLayoutInflater().inflate(R.layout.dialog_batch_settings, null);
    RadioGroup rgCrop = v.findViewById(R.id.batch_rg_crop);
    Button memorize = v.findViewById(R.id.batch_btn_memorize);

    ((RadioButton) v.findViewById(R.id.batch_rb_crop_auto))
        .setChecked(settings.getCropMode() == BatchScanSettings.CropMode.AUTO);
    RadioButton fixed = v.findViewById(R.id.batch_rb_crop_fixed);
    fixed.setChecked(settings.getCropMode() == BatchScanSettings.CropMode.FIXED);
    if (settings.getFixedCorners() == null) {
      fixed.setEnabled(false);
      fixed.setText(R.string.batch_crop_fixed_unavailable);
    }
    boolean exportAsJpeg = ExportPrefsHelper.isExportAsJpeg(appCtx);
    ((TextView) v.findViewById(R.id.batch_export_format))
        .setText(
            getString(
                R.string.batch_export_format,
                getString(
                    exportAsJpeg ? R.string.export_format_jpeg : R.string.export_format_pdf)));
    View multiGroup = v.findViewById(R.id.batch_jpeg_multipage_group);
    RadioGroup rgMulti = v.findViewById(R.id.batch_rg_jpeg_multipage);
    rgMulti.check(
        settings.getJpegMultiPage() == BatchScanSettings.JpegMultiPage.ZIP
            ? R.id.batch_rb_multi_zip
            : R.id.batch_rb_multi_numbered);
    multiGroup.setVisibility(exportAsJpeg ? View.VISIBLE : View.GONE);
    rgMulti.setOnCheckedChangeListener(
        (g, id) -> {
          settings.setJpegMultiPage(
              id == R.id.batch_rb_multi_zip
                  ? BatchScanSettings.JpegMultiPage.ZIP
                  : BatchScanSettings.JpegMultiPage.NUMBERED);
          updateUi();
        });

    rgCrop.setOnCheckedChangeListener(
        (g, id) -> {
          settings.setCropMode(
              id == R.id.batch_rb_crop_fixed
                  ? BatchScanSettings.CropMode.FIXED
                  : BatchScanSettings.CropMode.AUTO);
          clearRefusal();
          updateUi();
        });
    memorize.setOnClickListener(x -> memorizeFraming());

    settingsDialog =
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.batch_settings)
            .setView(v)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener(d -> settingsDialog = null)
            .show();
  }

  /**
   * Queries the folder's document provider: not to be called on every UI update.
   *
   * @return whether the inbox folder is usable
   */
  private boolean refreshFolderName() {
    folderName = null;
    if (!BatchScanPipeline.isInboxReady(requireContext())) return false;
    String s = ExportPrefsHelper.getInboxUri(requireContext());
    DocumentFile d = DocumentFile.fromTreeUri(requireContext(), Uri.parse(s));
    folderName = d != null && d.getName() != null ? d.getName() : s;
    return true;
  }

  /** What applies to the next scan, e.g. "PDF · OCR · folder Test · 2×". */
  private String summary() {
    List<String> parts = new ArrayList<>();
    if (!ExportPrefsHelper.isExportAsJpeg(appCtx)) {
      parts.add(getString(R.string.batch_format_pdf));
    } else {
      parts.add(
          getString(
              settings.getJpegMultiPage() == BatchScanSettings.JpegMultiPage.ZIP
                  ? R.string.batch_summary_jpeg_zip
                  : R.string.batch_summary_jpeg_numbered));
    }
    parts.add(
        getString(
            ExportPrefsHelper.isSkipOcr(appCtx)
                ? R.string.batch_summary_no_ocr
                : R.string.batch_summary_ocr));
    parts.add(
        folderName != null
            ? getString(R.string.batch_summary_folder, folderName)
            : getString(R.string.batch_summary_no_folder));
    parts.add(zoomLabel(zoomRatio));
    if (settings.getCropMode() == BatchScanSettings.CropMode.FIXED) {
      parts.add(
          getString(
              isFramingZoomMismatch()
                  ? R.string.batch_summary_refixed
                  : R.string.batch_summary_fixed));
    }
    return String.join(" · ", parts);
  }

  private String zoomLabel(float ratio) {
    return getString(R.string.camera_zoom_ratio, SavedCameraZoom.format(ratio));
  }

  /** FIXED mode with a framing memorized at another zoom than the bound camera's. */
  private boolean isFramingZoomMismatch() {
    return settings.getCropMode() == BatchScanSettings.CropMode.FIXED
        && camera != null
        && settings.getFixedCorners() != null
        && !BatchScanSettings.isSameZoom(settings.getFixedZoom(), zoomRatio);
  }

  /**
   * Captures a reference page and opens the framing editor, where the user validates / adjusts the
   * detected framing. The editor owns (and deletes) the capture file.
   */
  private void memorizeFraming() {
    if (sm.onCommand(VoiceCommand.SCAN) != BatchScanStateMachine.Action.CAPTURE) {
      refuseCapture();
      return;
    }
    if (feedback != null) feedback.understood();
    final float captureZoom = zoomRatio;
    capture(
        () -> File.createTempFile("batch_", ".jpg", requireContext().getCacheDir()),
        (file, exitRequested, focusMissed) -> { // a blurry photo shows in the editor
          if (exitRequested) { // "terminé" during the reference capture: just leave
            discard(file);
            exit();
            return;
          }
          if (isStateSaved()) { // the editor cannot be opened any more
            discard(file);
            failFramingCapture(false);
            return;
          }
          if (settingsDialog != null) settingsDialog.dismiss();
          Bundle args = new Bundle();
          args.putString(FramingEditorFragment.ARG_PATH, file.getAbsolutePath());
          args.putFloat(FramingEditorFragment.ARG_ZOOM, captureZoom);
          try {
            NavHostFragment.findNavController(this).navigate(R.id.navigation_batch_framing, args);
          } catch (RuntimeException e) {
            Log.w(TAG, "Cannot open framing editor", e);
            discard(file);
            if (feedback != null) feedback.error();
          }
        },
        this::discard,
        (msg, exitRequested) -> failFramingCapture(exitRequested));
  }
}
