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

import androidx.annotation.Nullable;
import androidx.camera.core.FocusMeteringResult;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Metering before a batch photo, with one second attempt when the focus is missed. CameraX fails
 * the future of a metering whose auto-cancel comes before the focus result.
 */
final class PreCaptureFocus {

  enum Outcome {
    OK("ok"),
    /** The second attempt succeeded. */
    RETRY("retry"),
    MISSED("missed"),
    /** No camera, or one that cannot autofocus. */
    NONE("none");

    final String label;

    Outcome(String label) {
      this.label = label;
    }
  }

  private PreCaptureFocus() {}

  /**
   * Runs {@code first} and, if it does not focus, {@code retry}.
   *
   * @param canFocus false for a camera without autofocus: one metering, outcome NONE
   * @param retry starts the second metering; {@code null} if it cannot be started anymore
   * @param executor runs the listeners of the futures
   * @param done called exactly once, whatever the outcome
   */
  static void run(
      boolean canFocus,
      Supplier<ListenableFuture<FocusMeteringResult>> first,
      Supplier<ListenableFuture<FocusMeteringResult>> retry,
      Executor executor,
      Consumer<Outcome> done) {
    attempt(
        first,
        executor,
        focused -> {
          if (!canFocus) done.accept(Outcome.NONE);
          else if (focused) done.accept(Outcome.OK);
          else
            attempt(retry, executor, again -> done.accept(again ? Outcome.RETRY : Outcome.MISSED));
        });
  }

  private static void attempt(
      Supplier<ListenableFuture<FocusMeteringResult>> start,
      Executor executor,
      Consumer<Boolean> focused) {
    ListenableFuture<FocusMeteringResult> future = null;
    try {
      future = start.get();
    } catch (RuntimeException e) {
      // counts as a missed focus; the camera classes log their own failures
    }
    if (future == null) {
      focused.accept(false);
      return;
    }
    final ListenableFuture<FocusMeteringResult> f = future;
    f.addListener(() -> focused.accept(isFocused(f)), executor);
  }

  /** For a completed future. */
  private static boolean isFocused(ListenableFuture<FocusMeteringResult> future) {
    try {
      @Nullable FocusMeteringResult result = future.get();
      return result != null && result.isFocusSuccessful();
    } catch (ExecutionException | CancellationException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
