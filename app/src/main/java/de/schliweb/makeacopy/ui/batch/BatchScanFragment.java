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
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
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
import androidx.appcompat.app.AlertDialog;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.Preview;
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
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import de.schliweb.makeacopy.voice.VoiceCommand;
import de.schliweb.makeacopy.voice.VoiceCommandListener;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

  /** How long the detected framing stays visible after a page's corners are resolved. */
  private static final long DETECTION_PREVIEW_MS = 1500;

  private static final int COLOR_DETECTED = Color.rgb(255, 102, 0); // as the crop overlay
  private static final int COLOR_FIXED = Color.rgb(0, 200, 255);
  private static final int COLOR_FALLBACK = Color.rgb(255, 255, 0);

  @Inject DocQuadRunner docQuadRunner;
  @Inject ScansRepository scansRepository;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final BatchScanStateMachine sm = new BatchScanStateMachine();
  private final Deque<BatchScanPipeline.Result> results = new ArrayDeque<>(); // executor thread
  private ExecutorService executor;

  private Context appCtx;
  private BatchScanSettings settings;
  private BatchScanPipeline pipeline;
  private BatchFeedback feedback;
  private VoiceCommandListener voice;
  private ImageCapture imageCapture;
  private boolean cameraBindRequested; // main thread; one bind per view lifetime
  private boolean lastAttemptSaved; // executor thread only
  private boolean retakePending; // main thread; framing retake waiting for the camera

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
  private TextView statusView;
  private TextView pagesView;
  private TextView lastView;
  private Button scanButton;
  @Nullable private DetectionPreviewView detectionPreview;
  @Nullable private AlertDialog settingsDialog;
  private final Runnable hideDetectionPreview =
      () -> {
        if (detectionPreview != null) detectionPreview.clear();
      };
  @Nullable private TextView inboxLabel;

  private boolean permissionsRequested; // ask at most once per fragment instance
  private ActivityResultLauncher<String[]> permissionLauncher;
  private ActivityResultLauncher<Uri> inboxPicker;

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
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
              if (hasPermissions()) {
                bindCamera();
                startVoiceIfReady();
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
    statusView = view.findViewById(R.id.batch_status);
    pagesView = view.findViewById(R.id.batch_pages);
    lastView = view.findViewById(R.id.batch_last);
    scanButton = view.findViewById(R.id.batch_button_scan);
    detectionPreview = view.findViewById(R.id.batch_detection_preview);

    appCtx = requireContext().getApplicationContext();
    settings = new BatchScanSettings(requireContext());
    pipeline = new BatchScanPipeline(requireContext(), docQuadRunner, scansRepository, settings);
    executor = Executors.newSingleThreadExecutor();
    voice = new VoiceCommandListener(requireContext(), this);
    feedback = new BatchFeedback(voice::pause);

    scanButton.setOnClickListener(v -> handleCommand(VoiceCommand.SCAN));
    view.findViewById(R.id.batch_button_done).setOnClickListener(v -> exit());
    view.findViewById(R.id.batch_button_settings).setOnClickListener(v -> showSettings());

    requireActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    if (hasPermissions()) {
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
    if (hasPermissions()) {
      bindCamera();
      startVoiceIfReady();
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
    main.removeCallbacksAndMessages(null);
    if (detectionPreview != null) detectionPreview.clear();
    detectionPreview = null;
    if (settingsDialog != null) settingsDialog.dismiss();
    settingsDialog = null;
    pipeline.setDetectionListener(null);
    voice.shutdown();
    feedback.release();
    executor.execute(pipeline::close); // after the already queued pages
    executor.shutdown();
    imageCapture = null;
    cameraBindRequested = false;
    previewView = null;
    super.onDestroyView();
  }

  // ---- camera ----

  private boolean hasPermissions() {
    return ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        && ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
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
          try {
            if (!isAdded() || previewView == null) {
              cameraBindRequested = false;
              return;
            }
            ProcessCameraProvider provider = future.get();
            int rotation =
                previewView.getDisplay() != null
                    ? previewView.getDisplay().getRotation()
                    : Surface.ROTATION_0;
            Preview preview = new Preview.Builder().setTargetRotation(rotation).build();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());
            ImageCapture capture =
                new ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(rotation)
                    .setJpegQuality(95)
                    .build();
            provider.bindToLifecycle(
                getViewLifecycleOwner(), CameraSelector.DEFAULT_BACK_CAMERA, preview, capture);
            imageCapture = capture;
            if (retakePending) {
              retakePending = false;
              memorizeFraming();
            }
          } catch (ExecutionException | InterruptedException | RuntimeException e) {
            Log.e(TAG, "Camera bind failed", e);
            cameraBindRequested = false; // allow a later retry
          }
        },
        ContextCompat.getMainExecutor(requireContext()));
  }

  /** Takes one picture into the cache dir; the caller of {@code onFile} owns (deletes) the file. */
  private void capture(boolean replacePrevious, Consumer<File> onFile) {
    if (imageCapture == null) {
      failCapture(null, replacePrevious);
      return;
    }
    main.removeCallbacks(hideDetectionPreview);
    if (detectionPreview != null) detectionPreview.clear();
    final File file;
    try {
      file = File.createTempFile("batch_", ".jpg", requireContext().getCacheDir());
    } catch (IOException e) {
      failCapture(e.getMessage(), replacePrevious);
      return;
    }
    voice.pause(BatchFeedback.SHUTTER_MUTE_MS);
    imageCapture.takePicture(
        new ImageCapture.OutputFileOptions.Builder(file).build(),
        ContextCompat.getMainExecutor(requireContext()),
        new ImageCapture.OnImageSavedCallback() {
          @Override
          public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
            if (!isUsable()) {
              discard(file);
              return;
            }
            sm.onCaptureFinished();
            onFile.accept(file);
            updateUi();
          }

          @Override
          public void onError(@NonNull ImageCaptureException e) {
            Log.e(TAG, "Capture failed", e);
            discard(file);
            if (!isUsable()) return;
            failCapture(e.getMessage(), replacePrevious);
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
          if (!isUsable() || detectionPreview == null || !isResumed()) {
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
          main.postDelayed(hideDetectionPreview, DETECTION_PREVIEW_MS);
        });
  }

  /** Outcome reported by the framing editor once this screen is shown again. */
  private void onFramingResult(@Nullable String outcome) {
    if (FramingEditorFragment.OUTCOME_SAVED.equals(outcome)) {
      if (feedback != null) feedback.saved();
      UIUtils.showToast(requireContext(), R.string.batch_framing_saved, Toast.LENGTH_SHORT);
    } else if (FramingEditorFragment.OUTCOME_RETAKE.equals(outcome)) {
      // The camera is bound again after the view was recreated; capture once it is ready.
      if (imageCapture != null) memorizeFraming();
      else retakePending = true;
    }
  }

  /** False once the fragment is detached or the executor is gone (mode left mid-capture). */
  private boolean isUsable() {
    return isAdded() && executor != null && !executor.isShutdown();
  }

  private static void discard(File file) {
    //noinspection ResultOfMethodCallIgnored
    file.delete();
  }

  private void failCapture(@Nullable String msg, boolean replacePrevious) {
    sm.onCaptureFinished();
    // A failed capture breaks the "refais" chain; the flag is owned by the executor thread.
    if (executor != null && !executor.isShutdown()) {
      executor.execute(() -> lastAttemptSaved = false);
    }
    feedback.error();
    setLast(
        getString(
            replacePrevious ? R.string.batch_last_failed_kept : R.string.batch_last_failed,
            String.valueOf(msg)));
    updateUi();
  }

  // ---- voice ----

  private void startVoiceIfReady() {
    if (!isAdded() || voiceState != VoiceState.STOPPED || !hasPermissions()) return;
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
    if (isAdded()) {
      setStatus(getString(R.string.batch_voice_error, message));
      feedback.error();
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
        capture(false, file -> enqueueProcessing(file, false));
        break;
      case UNDO:
        enqueueUndo();
        break;
      case REDO:
        // The previous page is only replaced once the new one is saved.
        capture(true, file -> enqueueProcessing(file, true));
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
    executor.execute(
        () -> {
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
                  default -> failedMsg(replace, String.valueOf(e.getMessage()));
                };
          } catch (Throwable t) {
            Log.w(TAG, "Processing failed", t);
            lastAttemptSaved = false;
            msg = failedMsg(replace, String.valueOf(t.getMessage()));
          }
          postResult(ok, msg);
        });
  }

  private String failedMsg(boolean replacePrevious, String reason) {
    return appCtx.getString(
        replacePrevious ? R.string.batch_last_failed_kept : R.string.batch_last_failed, reason);
  }

  private void enqueueUndo() {
    executor.execute(
        () -> {
          BatchScanPipeline.Result last = results.poll();
          final String msg;
          if (last == null) {
            msg = appCtx.getString(R.string.batch_nothing_to_undo);
          } else {
            pipeline.undo(last);
            lastAttemptSaved = false;
            msg = appCtx.getString(R.string.batch_last_undone);
          }
          final int count = results.size();
          main.post(
              () -> {
                if (!isAdded()) return;
                savedPages = count;
                setLast(msg);
                updateUi();
              });
        });
  }

  /** Posts the outcome of a processed page to the main thread (tone, counter, message). */
  private void postResult(boolean ok, String msg) {
    final int count = results.size();
    main.post(
        () -> {
          sm.onProcessingFinished();
          if (feedback == null || !isAdded()) return;
          savedPages = count;
          if (ok) feedback.saved();
          else feedback.error();
          setLast(msg);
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
    if (sm.onCommand(VoiceCommand.SCAN) != BatchScanStateMachine.Action.CAPTURE) return;
    feedback.understood();
    capture(
        false,
        file -> {
          if (settingsDialog != null) settingsDialog.dismiss();
          Bundle args = new Bundle();
          args.putString(FramingEditorFragment.ARG_PATH, file.getAbsolutePath());
          try {
            NavHostFragment.findNavController(this).navigate(R.id.navigation_batch_framing, args);
          } catch (RuntimeException e) {
            Log.w(TAG, "Cannot open framing editor", e);
            discard(file);
            feedback.error();
          }
        });
  }
}
