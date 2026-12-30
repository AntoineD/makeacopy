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

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;
import dagger.hilt.android.AndroidEntryPoint;
import de.schliweb.makeacopy.BuildConfig;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.batch.BatchCornerDetector;
import de.schliweb.makeacopy.batch.BatchScanSettings;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.crop.TrapezoidSelectionView;
import de.schliweb.makeacopy.utils.geom.Point;
import de.schliweb.makeacopy.utils.image.BitmapUtils;
import de.schliweb.makeacopy.utils.image.CoordinateTransformUtils;
import de.schliweb.makeacopy.utils.image.ImageLoader;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.inject.Inject;

/**
 * Lets the user validate and adjust the framing detected on a reference capture before it is
 * memorized for the FIXED crop mode. Wires {@link TrapezoidSelectionView} like the crop screen (no
 * curved mode). The capture file path is passed as argument; this fragment deletes the file when it
 * is finished with it.
 */
@AndroidEntryPoint
public class FramingEditorFragment extends Fragment {

  private static final String TAG = "FramingEditorFragment";
  public static final String ARG_PATH = "capture_path";

  /** Zoom ratio of the reference capture. */
  public static final String ARG_ZOOM = "capture_zoom";

  /** Fragment Result API key and fields used to report the outcome to the batch screen. */
  public static final String RESULT_KEY = "batch_framing_result";

  public static final String RESULT_OUTCOME = "outcome";
  public static final String OUTCOME_SAVED = "saved";
  public static final String OUTCOME_RETAKE = "retake";
  public static final String OUTCOME_CANCEL = "cancel";

  @Inject DocQuadRunner docQuadRunner;

  private ExecutorService executor;
  private ImageView imageView;
  private TrapezoidSelectionView selectionView;
  private View validateButton;
  @Nullable private Bitmap displayed; // what the views show; image coordinates refer to it
  private File captureFile;

  @Nullable
  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater,
      @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    return inflater.inflate(R.layout.fragment_batch_framing, container, false);
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    BatchScanFragment.applyTopInsets(view.findViewById(R.id.framing_hint));
    BatchScanFragment.applyBottomInsets(view.findViewById(R.id.framing_buttons));
    ViewCompat.requestApplyInsets(view);
    imageView = view.findViewById(R.id.framing_image);
    selectionView = view.findViewById(R.id.framing_selection);
    validateButton = view.findViewById(R.id.framing_validate);
    selectionView.setDocQuadRunner(docQuadRunner);
    validateButton.setEnabled(false);
    view.findViewById(R.id.framing_cancel).setOnClickListener(v -> finish(OUTCOME_CANCEL));
    view.findViewById(R.id.framing_retake).setOnClickListener(v -> finish(OUTCOME_RETAKE));
    validateButton.setOnClickListener(v -> validate());
    selectionView.setOnViewTransformChangedListener(this::syncImageWithOverlayTransform);
    // A zoomed matrix depends on the view's size: computed again when that changes
    imageView.addOnLayoutChangeListener(
        (v, l, t, r, b, ol, ot, or, ob) -> {
          if (selectionView != null && (r - l != or - ol || b - t != ob - ot)) {
            selectionView.setOnViewTransformChangedListener(this::syncImageWithOverlayTransform);
          }
        });

    String path = getArguments() != null ? getArguments().getString(ARG_PATH) : null;
    captureFile = path != null ? new File(path) : null;
    if (captureFile == null || !captureFile.exists()) {
      failLoad();
      return;
    }
    executor = Executors.newSingleThreadExecutor();
    final Context app = requireContext().getApplicationContext();
    executor.execute(
        () -> {
          Bitmap safe = null;
          Point[] corners = null;
          try {
            Bitmap full = ImageLoader.decode(app, captureFile.getAbsolutePath(), null);
            if (full != null) {
              corners = new BatchCornerDetector(app, docQuadRunner).detect(full);
              safe = BitmapUtils.ensureDisplaySafe(full);
              if (safe != full) {
                // Corners are in the decoded bitmap's pixels; the displayed one is downscaled.
                if (corners != null) {
                  corners =
                      BatchScanSettings.denormalize(
                          BatchScanSettings.normalize(corners, full.getWidth(), full.getHeight()),
                          safe.getWidth(),
                          safe.getHeight());
                }
                full.recycle();
              }
            }
          } catch (Throwable t) {
            Log.w(TAG, "load/detect failed", t);
          }
          final Bitmap display = safe;
          final Point[] cornersFinal = corners;
          View root = getView();
          if (root == null) return;
          root.post(() -> onLoaded(display, cornersFinal));
        });
  }

  private void onLoaded(@Nullable Bitmap safe, @Nullable Point[] corners) {
    if (!isAdded() || selectionView == null || safe == null) {
      if (isAdded() && safe == null) failLoad();
      return;
    }
    displayed = safe;
    imageView.setImageBitmap(safe);
    selectionView.setPreCroppedHint(false);
    // Known corners (or the default quad when detection failed): the view must not detect again.
    selectionView.setImageBitmapWithCorners(safe, corners);
    // As the crop screen: the magnifier shows the photo under the dragged corner
    selectionView.setMagnifierSourceView(imageView, null);
    validateButton.setEnabled(true);
  }

  /**
   * Moves the photo with the overlay's pan and zoom. Mirrors {@code
   * CropFragment#syncImageWithOverlayTransform}; keep in sync. The corners read from the overlay
   * stay unzoomed, so {@link #validate} needs no change.
   */
  private void syncImageWithOverlayTransform(float scale, float tx, float ty, Matrix viewMatrix) {
    ImageView image = imageView;
    if (image == null) return;
    boolean identity = Math.abs(scale - 1f) < 1e-4f && Math.abs(tx) < 1e-4f && Math.abs(ty) < 1e-4f;
    Drawable d = image.getDrawable();
    int vw = image.getWidth();
    int vh = image.getHeight();
    if (!BuildConfig.FEATURE_CROP_PAN_ZOOM || identity) {
      if (image.getScaleType() != ImageView.ScaleType.FIT_CENTER) {
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setImageMatrix(new Matrix());
      }
      image.setClipBounds(null);
      return;
    }
    if (d == null || d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0) return;
    if (vw <= 0 || vh <= 0) return;
    image.setClipBounds(new Rect(0, 0, vw, vh)); // the zoomed photo must not cover the buttons
    Matrix combined = new Matrix();
    combined.setRectToRect(
        new RectF(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight()),
        new RectF(0, 0, vw, vh),
        Matrix.ScaleToFit.CENTER);
    combined.postConcat(viewMatrix);
    image.setScaleType(ImageView.ScaleType.MATRIX);
    image.setImageMatrix(combined);
  }

  private void validate() {
    Bitmap bmp = displayed;
    if (bmp == null || !isAdded()) return;
    Point[] viewCorners = selectionView.getCorners();
    Point[] img =
        CoordinateTransformUtils.transformViewToImageCoordinates(viewCorners, bmp, imageView);
    if (img == null || img.length != 4) {
      UIUtils.showToast(
          requireContext(), R.string.batch_framing_capture_failed, Toast.LENGTH_SHORT);
      return;
    }
    // As CropFragment#performCrop: such a quad would be applied to every page
    if (!TrapezoidSelectionView.isValidImageQuad(img, bmp.getWidth(), bmp.getHeight())) {
      UIUtils.showToast(
          requireContext(),
          getString(
              R.string
                  .adjust_the_trapezoid_corners_to_select_the_area_to_crop_then_tap_the_crop_button),
          Toast.LENGTH_SHORT);
      return;
    }
    BatchScanSettings settings = new BatchScanSettings(requireContext());
    float zoom = getArguments() != null ? getArguments().getFloat(ARG_ZOOM, 1f) : 1f;
    settings.setFixedCornersFromPixels(img, bmp.getWidth(), bmp.getHeight(), zoom);
    settings.setCropMode(BatchScanSettings.CropMode.FIXED);
    finish(OUTCOME_SAVED);
  }

  /** Reports {@code outcome} to the batch screen and leaves. */
  private void finish(String outcome) {
    if (!isAdded()) return;
    Bundle result = new Bundle();
    result.putString(RESULT_OUTCOME, outcome);
    getParentFragmentManager().setFragmentResult(RESULT_KEY, result);
    NavHostFragment.findNavController(this).popBackStack();
  }

  private void failLoad() {
    UIUtils.showToast(requireContext(), R.string.batch_framing_load_failed, Toast.LENGTH_SHORT);
    finish(OUTCOME_CANCEL);
  }

  @Override
  public void onDestroyView() {
    if (executor != null) executor.shutdown();
    if (imageView != null) imageView.setImageDrawable(null);
    if (selectionView != null) {
      selectionView.setOnViewTransformChangedListener(null);
      selectionView.setImageBitmap(null);
    }
    displayed = null;
    imageView = null;
    selectionView = null;
    validateButton = null;
    super.onDestroyView();
  }

  @Override
  public void onDestroy() {
    if (captureFile != null && !requireActivity().isChangingConfigurations()) {
      //noinspection ResultOfMethodCallIgnored
      captureFile.delete();
    }
    super.onDestroy();
  }
}
