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
import android.content.Intent;
import android.content.pm.PackageManager;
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
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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

  @Inject DocQuadRunner docQuadRunner;
  @Inject ScansRepository scansRepository;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final BatchScanStateMachine sm = new BatchScanStateMachine();
  private final Deque<BatchScanPipeline.Result> results = new ArrayDeque<>(); // executor thread
  private ExecutorService executor;

  private android.content.Context appCtx;
  private BatchScanSettings settings;
  private BatchScanPipeline pipeline;
  private BatchFeedback feedback;
  private VoiceCommandListener voice;
  private ImageCapture imageCapture;
  private boolean voiceListening;
  private boolean voiceLoading;
  private int savedPages;
  private String lastMessage = "";

  private PreviewView previewView;
  private TextView statusView;
  private TextView pagesView;
  private TextView lastView;
  private Button scanButton;
  @Nullable private AlertDialogHolder settingsDialog;

  private ActivityResultLauncher<String[]> permissionLauncher;
  private ActivityResultLauncher<Uri> inboxPicker;

  /** Tiny holder so the inbox label of an open settings dialog can be refreshed. */
  private static final class AlertDialogHolder {
    TextView inboxLabel;
  }

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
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

    appCtx = requireContext().getApplicationContext();
    settings = new BatchScanSettings(requireContext());
    pipeline = new BatchScanPipeline(requireContext(), docQuadRunner, scansRepository, settings);
    executor = Executors.newSingleThreadExecutor();
    voice = new VoiceCommandListener(requireContext(), this);
    feedback = new BatchFeedback(ms -> voice.pause(ms));

    scanButton.setOnClickListener(v -> handleCommand(VoiceCommand.SCAN));
    view.findViewById(R.id.batch_button_done).setOnClickListener(v -> exit());
    view.findViewById(R.id.batch_button_settings).setOnClickListener(v -> showSettings());

    requireActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    updateUi();
  }

  @Override
  public void onResume() {
    super.onResume();
    if (hasPermissions()) {
      bindCamera();
      startVoiceIfReady();
    } else {
      permissionLauncher.launch(
          new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO});
    }
  }

  @Override
  public void onPause() {
    voice.stop();
    voiceListening = false;
    voiceLoading = false;
    super.onPause();
  }

  @Override
  public void onDestroyView() {
    requireActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    main.removeCallbacksAndMessages(null);
    voice.shutdown();
    feedback.release();
    executor.shutdown(); // already queued pages still finish
    imageCapture = null;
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

  private void bindCamera() {
    final ListenableFuture<ProcessCameraProvider> future =
        ProcessCameraProvider.getInstance(requireContext());
    future.addListener(
        () -> {
          try {
            if (!isAdded() || previewView == null) return;
            ProcessCameraProvider provider = future.get();
            int rotation =
                previewView.getDisplay() != null
                    ? previewView.getDisplay().getRotation()
                    : Surface.ROTATION_0;
            Preview preview = new Preview.Builder().setTargetRotation(rotation).build();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());
            imageCapture =
                new ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(rotation)
                    .setJpegQuality(95)
                    .build();
            provider.unbindAll();
            provider.bindToLifecycle(
                getViewLifecycleOwner(), CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture);
          } catch (ExecutionException | InterruptedException | RuntimeException e) {
            Log.e(TAG, "Camera bind failed", e);
          }
        },
        ContextCompat.getMainExecutor(requireContext()));
  }

  /** Takes one picture into the cache dir; the caller of {@code onFile} owns (deletes) the file. */
  private void capture(Consumer<File> onFile) {
    if (imageCapture == null) {
      sm.onCaptureFinished();
      feedback.error();
      updateUi();
      return;
    }
    final File file;
    try {
      file = File.createTempFile("batch_", ".jpg", requireContext().getCacheDir());
    } catch (IOException e) {
      sm.onCaptureFinished();
      feedback.error();
      updateUi();
      return;
    }
    voice.pause(1000); // shutter
    imageCapture.takePicture(
        new ImageCapture.OutputFileOptions.Builder(file).build(),
        ContextCompat.getMainExecutor(requireContext()),
        new ImageCapture.OnImageSavedCallback() {
          @Override
          public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
            sm.onCaptureFinished();
            onFile.accept(file);
            updateUi();
          }

          @Override
          public void onError(@NonNull ImageCaptureException e) {
            Log.e(TAG, "Capture failed", e);
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            sm.onCaptureFinished();
            feedback.error();
            setLast(getString(R.string.batch_last_failed, String.valueOf(e.getMessage())));
            updateUi();
          }
        });
  }

  // ---- voice ----

  private void startVoiceIfReady() {
    if (!isAdded() || voiceListening || voiceLoading || !hasPermissions()) return;
    if (!BatchScanPipeline.isInboxReady(requireContext())) {
      setStatus(getString(R.string.batch_need_inbox));
      return;
    }
    voiceLoading = true;
    updateUi();
    voice.start();
  }

  @Override
  public void onListening() {
    voiceLoading = false;
    voiceListening = true;
    updateUi();
  }

  @Override
  public void onError(String message) {
    voiceLoading = false;
    voiceListening = false;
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
    boolean needsInbox = command == VoiceCommand.SCAN || command == VoiceCommand.REFAIS;
    if (needsInbox && !BatchScanPipeline.isInboxReady(requireContext())) {
      feedback.error();
      setStatus(getString(R.string.batch_need_inbox));
      return;
    }
    BatchScanStateMachine.Action action = sm.onCommand(command);
    switch (action) {
      case CAPTURE:
        feedback.understood();
        capture(this::enqueueProcessing);
        break;
      case UNDO:
        feedback.understood();
        enqueueUndo();
        break;
      case REDO:
        feedback.understood();
        enqueueUndo();
        capture(this::enqueueProcessing);
        break;
      case PAUSE:
      case RESUME:
        feedback.understood();
        break;
      case EXIT:
        feedback.understood();
        exit();
        break;
      case NONE:
      default:
        break;
    }
    updateUi();
  }

  private void exit() {
    if (!isAdded()) return;
    NavHostFragment.findNavController(this).popBackStack();
  }

  // ---- processing (single executor thread) ----

  private void enqueueProcessing(File file) {
    sm.onProcessingStarted();
    updateUi();
    executor.execute(
        () -> {
          String msg;
          boolean ok = false;
          boolean noDoc = false;
          try {
            BatchScanPipeline.Result r = pipeline.process(file);
            results.push(r);
            msg = getStringSafe(R.string.batch_last_saved, displayName(r.exportUri()));
            ok = true;
          } catch (BatchScanPipeline.PipelineException e) {
            noDoc = e.noDocument;
            msg =
                noDoc
                    ? getStringSafe(R.string.batch_last_no_document)
                    : getStringSafe(R.string.batch_last_failed, String.valueOf(e.getMessage()));
          } catch (Throwable t) {
            Log.w(TAG, "Processing failed", t);
            msg = getStringSafe(R.string.batch_last_failed, String.valueOf(t.getMessage()));
          }
          final boolean okF = ok;
          final String msgF = msg;
          final int count = results.size();
          main.post(
              () -> {
                sm.onProcessingFinished();
                if (feedback == null || !isAdded()) return;
                savedPages = count;
                if (okF) feedback.saved();
                else feedback.error();
                setLast(msgF);
                updateUi();
              });
        });
  }

  private void enqueueUndo() {
    executor.execute(
        () -> {
          BatchScanPipeline.Result last = results.poll();
          final String msg;
          if (last == null) {
            msg = getStringSafe(R.string.batch_nothing_to_undo);
          } else {
            pipeline.undo(last);
            msg = getStringSafe(R.string.batch_last_undone);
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

  private String displayName(Uri uri) {
    DocumentFile f = DocumentFile.fromSingleUri(appCtx, uri);
    return f != null && f.getName() != null ? f.getName() : "";
  }

  private String getStringSafe(int id, Object... args) {
    return appCtx.getString(id, args);
  }

  // ---- UI ----

  private void setStatus(String s) {
    if (statusView != null) statusView.setText(s);
  }

  private void setLast(String s) {
    lastMessage = s;
    if (lastView != null) lastView.setText(s);
  }

  private void updateUi() {
    if (statusView == null || !isAdded()) return;
    String status;
    if (voiceLoading) {
      status = getString(R.string.batch_status_loading);
    } else if (sm.getState() == BatchScanStateMachine.State.CAPTURING) {
      status = getString(R.string.batch_status_capturing);
    } else if (sm.getState() == BatchScanStateMachine.State.PAUSED) {
      status = getString(R.string.batch_status_paused);
    } else if (voiceListening) {
      status = getString(R.string.batch_status_listening);
    } else {
      status = statusView.getText().toString();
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
    TextView inboxLabel = v.findViewById(R.id.batch_inbox_label);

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

    AlertDialogHolder holder = new AlertDialogHolder();
    holder.inboxLabel = inboxLabel;
    settingsDialog = holder;
    refreshInboxLabel();

    new MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.batch_settings)
        .setView(v)
        .setPositiveButton(android.R.string.ok, null)
        .setOnDismissListener(d -> settingsDialog = null)
        .show();
  }

  private void refreshInboxLabel() {
    if (settingsDialog == null || settingsDialog.inboxLabel == null || !isAdded()) return;
    String s = ExportPrefsHelper.getInboxUri(requireContext());
    String text;
    if (s == null) {
      text = getString(R.string.batch_inbox_none);
    } else {
      DocumentFile d = DocumentFile.fromTreeUri(requireContext(), Uri.parse(s));
      String name = d != null && d.getName() != null ? d.getName() : s;
      text = getString(R.string.batch_inbox_current, name);
    }
    settingsDialog.inboxLabel.setText(text);
  }

  /** Captures a reference page, detects it and stores its corners for FIXED mode. */
  private void memorizeFraming() {
    if (sm.onCommand(VoiceCommand.SCAN) != BatchScanStateMachine.Action.CAPTURE) return;
    feedback.understood();
    capture(
        file ->
            executor.execute(
                () -> {
                  double[][] c = pipeline.detectNormalized(file);
                  if (c != null) settings.setFixedCorners(c);
                  final boolean ok = c != null;
                  main.post(
                      () -> {
                        if (!isAdded()) return;
                        if (ok) feedback.saved();
                        else feedback.error();
                        Toast.makeText(
                                requireContext(),
                                ok ? R.string.batch_framing_saved : R.string.batch_framing_failed,
                                Toast.LENGTH_SHORT)
                            .show();
                      });
                }));
  }
}
