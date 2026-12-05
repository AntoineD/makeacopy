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
import android.content.Intent;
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
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AlertDialog;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraControl;
import androidx.camera.core.CameraSelector;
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
import androidx.documentfile.provider.DocumentFile;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.common.util.concurrent.ListenableFuture;
import dagger.hilt.android.AndroidEntryPoint;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.batch.BatchFeedback;
import de.schliweb.makeacopy.batch.BatchScanPipeline;
import de.schliweb.makeacopy.batch.BatchScanSettings;
import de.schliweb.makeacopy.batch.BatchScanStateMachine;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.camera.CameraCornersOverlay;
import de.schliweb.makeacopy.ui.camera.CameraFragment;
import de.schliweb.makeacopy.ui.camera.FocusRingView;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.ui.HapticsUtils;
import de.schliweb.makeacopy.utils.ui.ScreenProtection;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import de.schliweb.makeacopy.voice.VoiceCommand;
import de.schliweb.makeacopy.voice.VoiceCommandListener;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.inject.Inject;

/**
 * Voice batch scan: phone on a stand, the user swaps the page and says "scan". Each page becomes
 * one separate file in the inbox folder. Capture is exclusive; processing runs on a single-thread
 * queue so the next page can be placed meanwhile.
 */
@AndroidEntryPoint
public class BatchScanFragment extends Fragment implements VoiceCommandListener.Callback {

  private static final String TAG = "BatchScanFragment";

  /** Shared with the pipeline so one logcat filter shows capture and processing timings. */
  private static final String TIMING_TAG = "BatchScanPipeline";

  /** How long the detected framing stays visible after a page's corners are resolved. */
  private static final long DETECTION_PREVIEW_MS = 1500;

  private static final int COLOR_DETECTED = Color.rgb(255, 102, 0); // as the crop overlay
  private static final int COLOR_FIXED = Color.rgb(0, 200, 255);
  private static final int COLOR_FALLBACK = Color.rgb(255, 255, 0);

  @Inject DocQuadRunner docQuadRunner;
  @Inject ScansRepository scansRepository;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final BatchScanStateMachine sm = new BatchScanStateMachine();
  // Fragment lifetime: queued pages keep draining (in order) while the view is rebuilt.
  private final Deque<BatchScanPipeline.Result> results = new ArrayDeque<>(); // executor thread
  private ExecutorService executor;

  private Context appCtx;
  private BatchScanSettings settings;
  private BatchScanPipeline pipeline;
  private BatchFeedback feedback;
  private VoiceCommandListener voice;
  private ImageCapture imageCapture;
  @Nullable private Camera camera; // bound camera, for tap-to-focus
  // Live document detection overlay (mirrors CameraFragment's analysis; always on in batch mode).
  @Nullable private LiveCornerAnalyzer liveAnalyzer;
  @Nullable private CameraCornersOverlay cornersOverlay;
  // Live analysis runs only while neither a capture nor the detection preview is active.
  private boolean capturing; // main thread
  private boolean previewShown; // main thread
  private int tapToFocusRequestId; // main thread; ignores superseded focus results
  private boolean cameraBindRequested; // main thread; one bind per view lifetime
  private boolean lastAttemptSaved; // executor thread only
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

  private int savedPages;
  private String lastMessage = "";

  private PreviewView previewView;
  @Nullable private FocusRingView focusRing;
  private TextView statusView;
  private TextView pagesView;
  private TextView lastView;
  private Button scanButton;
  @Nullable private DetectionPreviewView detectionPreview;
  @Nullable private AlertDialog settingsDialog;
  private final Runnable hideDetectionPreview =
      () -> {
        if (detectionPreview != null) detectionPreview.clear();
        previewShown = false;
        syncLiveAnalysis();
      };
  @Nullable private TextView inboxLabel;

  private boolean permissionsRequested; // ask at most once per fragment instance
  private ActivityResultLauncher<String[]> permissionLauncher;
  private ActivityResultLauncher<Uri> inboxPicker;

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    appCtx = requireContext().getApplicationContext();
    settings = new BatchScanSettings(appCtx);
    pipeline = new BatchScanPipeline(appCtx, docQuadRunner, scansRepository, settings);
    executor = Executors.newSingleThreadExecutor();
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
                if (hasMicPermission()) startVoiceIfReady();
                else setStatus(getString(R.string.batch_mic_denied));
              } else {
                setStatus(getString(R.string.batch_need_permissions));
              }
            });
    inboxPicker =
        registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(),
            uri -> {
              if (uri == null) return;
              try {
                requireContext()
                    .getContentResolver()
                    .takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
              } catch (SecurityException e) {
                Log.w(TAG, "takePersistableUriPermission failed", e);
              }
              ExportPrefsHelper.setInboxUri(requireContext(), uri.toString());
              refreshInboxLabel();
              startVoiceIfReady();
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
    scanButton = view.findViewById(R.id.batch_button_scan);
    detectionPreview = view.findViewById(R.id.batch_detection_preview);

    voice = new VoiceCommandListener(requireContext(), this);
    feedback = new BatchFeedback(voice::pause);

    scanButton.setOnClickListener(v -> handleCommand(VoiceCommand.SCAN));
    view.findViewById(R.id.batch_button_done).setOnClickListener(v -> exit());
    view.findViewById(R.id.batch_button_settings).setOnClickListener(v -> showSettings());

    requireActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    if (hasCameraPermission()) {
      bindCamera();
    } else if (!permissionsRequested) {
      permissionsRequested = true;
      permissionLauncher.launch(
          new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO});
    }
    updateUi();
  }

  @Override
  public void onResume() {
    super.onResume();
    pipeline.setDetectionListener(this::onCornersResolved); // preview only while visible
    if (hasCameraPermission()) {
      bindCamera();
      if (hasMicPermission()) startVoiceIfReady();
      else if (permissionsRequested) setStatus(getString(R.string.batch_mic_denied));
    } else if (permissionsRequested) {
      setStatus(getString(R.string.batch_need_permissions));
    }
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
    scanButton = null;
    super.onDestroyView();
  }

  @Override
  public void onDestroy() {
    main.removeCallbacksAndMessages(null);
    pipeline.setDetectionListener(null);
    executor.execute(pipeline::close); // after the already queued pages
    executor.shutdown();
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
      camera =
          provider.bindToLifecycle(
              getViewLifecycleOwner(), CameraSelector.DEFAULT_BACK_CAMERA, group);
      if (cornersOverlay != null) {
        liveAnalyzer =
            new LiveCornerAnalyzer(appCtx, docQuadRunner, previewView, cornersOverlay, main);
        liveAnalyzer.attach(analysis);
        syncLiveAnalysis();
      }
      imageCapture = capture;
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
              if (isFocusMeteringCancellation(e)) return;
              Log.w(TAG, "Tap-to-focus failed", e);
              if (focusRing != null) focusRing.onFocusResult(false);
            }
          },
          ContextCompat.getMainExecutor(requireContext()));
    } catch (RuntimeException e) {
      Log.w(TAG, "Tap-to-focus could not be started", e);
    }
  }

  private static boolean isFocusMeteringCancellation(Throwable t) {
    for (; t != null; t = t.getCause()) {
      if (t instanceof CameraControl.OperationCanceledException) return true;
    }
    return false;
  }

  /** Takes one picture into the cache dir; the caller of {@code onFile} owns (deletes) the file. */
  private void capture(Consumer<File> onFile, Consumer<String> onFail) {
    if (imageCapture == null) {
      onFail.accept(appCtx.getString(R.string.batch_reason_camera_not_ready));
      return;
    }
    final long tCommand = SystemClock.elapsedRealtime();
    main.removeCallbacks(hideDetectionPreview);
    if (detectionPreview != null) detectionPreview.clear();
    final File file;
    try {
      file = File.createTempFile("batch_", ".jpg", requireContext().getCacheDir());
    } catch (IOException e) {
      onFail.accept(e.getMessage());
      return;
    }
    voice.pause(BatchFeedback.SHUTTER_MUTE_MS);
    capturing = true; // as CameraFragment#captureImage: no analysis while shooting
    previewShown = false;
    syncLiveAnalysis();
    final ImageCapture ic = imageCapture;
    // Pre-capture AF/AE/AWB lock as in CameraFragment#captureImage (no manual focus in batch).
    // The shot is taken whether or not the lock succeeds.
    if (camera != null && previewView != null) {
      MeteringPoint center =
          previewView
              .getMeteringPointFactory()
              .createPoint(previewView.getWidth() / 2f, previewView.getHeight() / 2f);
      ListenableFuture<FocusMeteringResult> fut =
          camera
              .getCameraControl()
              .startFocusAndMetering(CameraFragment.buildPreCaptureMeteringAction(center, false));
      fut.addListener(
          () -> takePicture(ic, file, onFile, onFail, tCommand),
          ContextCompat.getMainExecutor(requireContext()));
    } else {
      takePicture(ic, file, onFile, onFail, tCommand);
    }
  }

  private void takePicture(
      ImageCapture ic, File file, Consumer<File> onFile, Consumer<String> onFail, long tCommand) {
    if (!isAdded() || imageCapture != ic) { // view destroyed while metering
      discard(file);
      onFail.accept(appCtx.getString(R.string.batch_reason_camera_not_ready));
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
                      + (now - tCommand));
            }
            // Short haptic tick confirms the capture, as in CameraFragment.
            HapticsUtils.vibrateOneShot(getContext(), 30L);
            capturing = false;
            syncLiveAnalysis();
            sm.onCaptureFinished();
            if (!isViewAlive() || !isExecutorAlive()) {
              discard(file);
              return;
            }
            onFile.accept(file);
            updateUi();
          }

          @Override
          public void onError(@NonNull ImageCaptureException e) {
            Log.e(TAG, "Capture failed", e);
            capturing = false;
            syncLiveAnalysis();
            discard(file);
            onFail.accept(e.getMessage());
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
          @ColorInt
          int color =
              switch (source) {
                case FIXED -> COLOR_FIXED;
                case FALLBACK_PREVIOUS -> COLOR_FALLBACK;
                default -> COLOR_DETECTED;
              };
          String label =
              switch (source) {
                case FIXED -> getString(R.string.batch_preview_fixed);
                case FALLBACK_PREVIOUS -> getString(R.string.batch_preview_fallback);
                default -> null;
              };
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
      if (isAdded())
        UIUtils.showToast(requireContext(), R.string.batch_framing_saved, Toast.LENGTH_SHORT);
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
    return executor != null && !executor.isShutdown();
  }

  private static void discard(File file) {
    //noinspection ResultOfMethodCallIgnored
    file.delete();
  }

  private void failCapture(@Nullable String msg, boolean replacePrevious) {
    sm.onCaptureFinished();
    // A failed capture breaks the "refais" chain; the flag is owned by the executor thread.
    if (isExecutorAlive()) executor.execute(() -> lastAttemptSaved = false);
    if (!isViewAlive()) return;
    if (feedback != null) feedback.error();
    setLast(
        getString(
            replacePrevious ? R.string.batch_last_failed_kept : R.string.batch_last_failed,
            reasonOrUnknown(msg)));
    updateUi();
  }

  /** Failure of the framing reference capture: must not touch the batch page state. */
  private void failFramingCapture() {
    sm.onCaptureFinished();
    if (!isViewAlive()) return;
    if (feedback != null) feedback.error();
    UIUtils.showToast(requireContext(), R.string.batch_framing_capture_failed, Toast.LENGTH_SHORT);
    updateUi();
  }

  /** The state machine refused a capture (paused / already capturing). */
  private void refuseCapture() {
    if (!isViewAlive()) return;
    if (feedback != null) feedback.error();
    UIUtils.showToast(requireContext(), R.string.batch_capture_busy, Toast.LENGTH_SHORT);
  }

  // ---- voice ----

  private void startVoiceIfReady() {
    if (!isAdded() || voiceState != VoiceState.STOPPED || !hasMicPermission()) return;
    if (!VoiceCommandListener.isModelBundled(requireContext())) {
      setStatus(getString(R.string.batch_model_missing));
      return;
    }
    if (!BatchScanPipeline.isInboxReady(requireContext())) {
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
    if (isViewAlive()) {
      setStatus(getString(R.string.batch_voice_error, message));
      if (feedback != null) feedback.error();
    }
  }

  @Override
  public void onCommand(VoiceCommand command) {
    if (isAdded() && previewView != null) handleCommand(command);
  }

  private void handleCommand(VoiceCommand command) {
    if ((command == VoiceCommand.SCAN || command == VoiceCommand.REFAIS)
        && !BatchScanPipeline.isInboxReady(requireContext())) {
      feedback.error();
      setStatus(getString(R.string.batch_need_inbox));
      return;
    }
    BatchScanStateMachine.Action action = sm.onCommand(command);
    if (action != BatchScanStateMachine.Action.NONE) feedback.understood();
    switch (action) {
      case CAPTURE:
        capture(file -> enqueueProcessing(file, false), msg -> failCapture(msg, false));
        break;
      case UNDO:
        enqueueUndo();
        break;
      case REDO:
        // The previous page is only replaced once the new one is saved.
        capture(file -> enqueueProcessing(file, true), msg -> failCapture(msg, true));
        break;
      case EXIT:
        exit();
        break;
      default: // PAUSE, RESUME (state only) and NONE
        break;
    }
    updateUi();
  }

  private void exit() {
    if (!isAdded()) return;
    NavHostFragment.findNavController(this).popBackStack();
  }

  // ---- processing (single executor thread) ----

  private void enqueueProcessing(File file, boolean replacePrevious) {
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
          String msg;
          boolean ok = false;
          // Only replace when the last attempt was actually saved; otherwise the top of the stack
          // is an older page the user did not ask to redo (failed attempt or "annule").
          final boolean replace = replacePrevious && lastAttemptSaved;
          try {
            BatchScanPipeline.Result r = pipeline.process(file);
            if (replace) {
              // Single-threaded, ordered executor: a previous page still being processed when
              // "refais" was said has already been pushed by the time this task reaches here.
              BatchScanPipeline.Result prev = results.poll();
              if (prev != null) pipeline.undo(prev); // best-effort, failures logged in undo
            }
            results.push(r);
            lastAttemptSaved = true;
            msg =
                appCtx.getString(
                    replace ? R.string.batch_last_replaced : R.string.batch_last_saved,
                    displayName(r.exportUri()));
            ok = true;
          } catch (BatchScanPipeline.PipelineException e) {
            lastAttemptSaved = false;
            msg =
                switch (e.reason) {
                  case NO_DOCUMENT -> failedMsg(
                      replace, appCtx.getString(R.string.batch_last_no_document));
                  case NO_FRAMING -> failedMsg(
                      replace, appCtx.getString(R.string.batch_last_no_framing));
                  default -> failedMsg(replace, reasonOrUnknown(e.getMessage()));
                };
          } catch (Throwable t) {
            Log.w(TAG, "Processing failed", t);
            lastAttemptSaved = false;
            msg = failedMsg(replace, reasonOrUnknown(t.getMessage()));
          }
          postResult(ok, msg);
        });
  }

  private String reasonOrUnknown(@Nullable String reason) {
    return reason == null || reason.isBlank()
        ? appCtx.getString(R.string.batch_reason_unknown)
        : reason;
  }

  private String failedMsg(boolean replacePrevious, String reason) {
    return appCtx.getString(
        replacePrevious ? R.string.batch_last_failed_kept : R.string.batch_last_failed, reason);
  }

  private void enqueueUndo() {
    executor.execute(
        () -> {
          final String msg;
          // Last attempt failed: the top of the stack is an older good page the user did not
          // ask to delete. Delete nothing; a second "annule" then removes it.
          if (!lastAttemptSaved) {
            if (results.isEmpty()) {
              msg = appCtx.getString(R.string.batch_nothing_to_undo);
            } else {
              lastAttemptSaved = true;
              msg = appCtx.getString(R.string.batch_undo_after_failure);
            }
            postUndoResult(msg);
            return;
          }
          BatchScanPipeline.Result last = results.poll();
          if (last == null) {
            msg = appCtx.getString(R.string.batch_nothing_to_undo);
          } else {
            pipeline.undo(last);
            lastAttemptSaved = false;
            msg = appCtx.getString(R.string.batch_last_undone);
          }
          postUndoResult(msg);
        });
  }

  private void postUndoResult(String msg) {
    final int count = results.size();
    main.post(
        () -> {
          savedPages = count;
          lastMessage = msg;
          if (isViewAlive()) updateUi();
        });
  }

  /** Posts the outcome of a processed page to the main thread (tone, counter, message). */
  private void postResult(boolean ok, String msg) {
    final int count = results.size();
    main.post(
        () -> {
          // Bookkeeping regardless of the view; only the UI part is guarded.
          sm.onProcessingFinished();
          savedPages = count;
          lastMessage = msg;
          if (!isViewAlive() || feedback == null) return;
          if (ok) feedback.saved();
          else feedback.error();
          updateUi();
        });
  }

  private String displayName(Uri uri) {
    DocumentFile f = DocumentFile.fromSingleUri(appCtx, uri);
    return f != null && f.getName() != null ? f.getName() : "";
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
      status = getString(R.string.batch_status_capturing);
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
    pagesView.setText(getString(R.string.batch_pages, savedPages));
    lastView.setText(lastMessage);
    scanButton.setEnabled(sm.getState() == BatchScanStateMachine.State.IDLE);
  }

  // ---- settings ----

  private void showSettings() {
    View v = getLayoutInflater().inflate(R.layout.dialog_batch_settings, null);
    RadioGroup rgCrop = v.findViewById(R.id.batch_rg_crop);
    RadioGroup rgFormat = v.findViewById(R.id.batch_rg_format);
    MaterialSwitch ocr = v.findViewById(R.id.batch_switch_ocr);
    Button memorize = v.findViewById(R.id.batch_btn_memorize);
    Button chooseInbox = v.findViewById(R.id.batch_btn_choose_inbox);
    inboxLabel = v.findViewById(R.id.batch_inbox_label);

    ((RadioButton) v.findViewById(R.id.batch_rb_crop_auto))
        .setChecked(settings.getCropMode() == BatchScanSettings.CropMode.AUTO);
    ((RadioButton) v.findViewById(R.id.batch_rb_crop_fixed))
        .setChecked(settings.getCropMode() == BatchScanSettings.CropMode.FIXED);
    ((RadioButton) v.findViewById(R.id.batch_rb_pdf)).setChecked(!settings.isJpeg());
    ((RadioButton) v.findViewById(R.id.batch_rb_jpeg)).setChecked(settings.isJpeg());
    ocr.setChecked(settings.isOcrEnabled());

    rgCrop.setOnCheckedChangeListener(
        (g, id) ->
            settings.setCropMode(
                id == R.id.batch_rb_crop_fixed
                    ? BatchScanSettings.CropMode.FIXED
                    : BatchScanSettings.CropMode.AUTO));
    rgFormat.setOnCheckedChangeListener((g, id) -> settings.setJpeg(id == R.id.batch_rb_jpeg));
    ocr.setOnCheckedChangeListener((b, checked) -> settings.setOcrEnabled(checked));
    memorize.setOnClickListener(x -> memorizeFraming());
    chooseInbox.setOnClickListener(x -> inboxPicker.launch(null));

    refreshInboxLabel();

    settingsDialog =
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.batch_settings)
            .setView(v)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener(
                d -> {
                  inboxLabel = null;
                  settingsDialog = null;
                })
            .show();
  }

  private void refreshInboxLabel() {
    if (inboxLabel == null || !isAdded()) return;
    String s = ExportPrefsHelper.getInboxUri(requireContext());
    String text;
    if (s == null) {
      text = getString(R.string.batch_inbox_none);
    } else {
      DocumentFile d = DocumentFile.fromTreeUri(requireContext(), Uri.parse(s));
      String name = d != null && d.getName() != null ? d.getName() : s;
      text = getString(R.string.batch_inbox_current, name);
    }
    inboxLabel.setText(text);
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
    capture(
        file -> {
          if (settingsDialog != null) settingsDialog.dismiss();
          Bundle args = new Bundle();
          args.putString(FramingEditorFragment.ARG_PATH, file.getAbsolutePath());
          try {
            NavHostFragment.findNavController(this).navigate(R.id.navigation_batch_framing, args);
          } catch (RuntimeException e) {
            Log.w(TAG, "Cannot open framing editor", e);
            discard(file);
            if (feedback != null) feedback.error();
          }
        },
        msg -> failFramingCapture());
  }
}
