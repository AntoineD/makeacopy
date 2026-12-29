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

import static org.junit.Assert.assertEquals;

import androidx.camera.core.FocusMeteringResult;
import com.google.common.util.concurrent.ListenableFuture;
import de.schliweb.makeacopy.ui.batch.PreCaptureFocus.Outcome;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.junit.Test;

public class PreCaptureFocusTest {

  private final List<Outcome> outcomes = new ArrayList<>();
  private int firstStarts;
  private int retryStarts;

  @Test
  public void successAtOnceIsASingleAttempt() {
    run(true, () -> result(true), () -> result(true));
    assertAttempts(Outcome.OK, 0);
  }

  @Test
  public void secondAttemptSucceeds() {
    run(true, () -> result(false), () -> result(true));
    assertAttempts(Outcome.RETRY, 1);
  }

  @Test
  public void bothAttemptsFail() {
    run(true, () -> result(false), () -> result(false));
    assertAttempts(Outcome.MISSED, 1);
  }

  @Test
  public void failedAndCancelledFuturesAreMisses() {
    run(true, () -> failed(new Exception("auto-cancel")), () -> cancelled());
    assertAttempts(Outcome.MISSED, 1);
  }

  @Test
  public void exceptionWhenStartingIsAMiss() {
    Supplier<ListenableFuture<FocusMeteringResult>> broken =
        () -> {
          throw new IllegalStateException("closed");
        };
    run(true, broken, broken);
    assertAttempts(Outcome.MISSED, 1);
  }

  @Test
  public void retryThatCannotStartIsAMiss() {
    run(true, () -> result(false), () -> null);
    assertAttempts(Outcome.MISSED, 1);
  }

  @Test
  public void cameraWithoutAutofocusIsNotRetried() {
    run(false, () -> result(false), () -> result(true));
    assertAttempts(Outcome.NONE, 0);
  }

  @Test
  public void waitsForTheFuture() {
    Metering pending = new Metering();
    run(true, () -> pending, () -> result(true));
    assertEquals(List.of(), outcomes);
    pending.complete(FocusMeteringResult.create(true));
    assertAttempts(Outcome.OK, 0);
  }

  private void run(
      boolean canFocus,
      Supplier<ListenableFuture<FocusMeteringResult>> first,
      Supplier<ListenableFuture<FocusMeteringResult>> retry) {
    PreCaptureFocus.run(
        canFocus,
        () -> {
          firstStarts++;
          return first.get();
        },
        () -> {
          retryStarts++;
          return retry.get();
        },
        Runnable::run,
        outcomes::add);
  }

  /** The completion was called exactly once. */
  private void assertAttempts(Outcome outcome, int retries) {
    assertEquals(List.of(outcome), outcomes);
    assertEquals(1, firstStarts);
    assertEquals(retries, retryStarts);
  }

  private static Metering result(boolean focused) {
    Metering m = new Metering();
    m.complete(FocusMeteringResult.create(focused));
    return m;
  }

  private static Metering failed(Exception e) {
    Metering m = new Metering();
    m.completeExceptionally(e);
    return m;
  }

  private static Metering cancelled() {
    Metering m = new Metering();
    m.cancel(false);
    return m;
  }

  private static final class Metering extends CompletableFuture<FocusMeteringResult>
      implements ListenableFuture<FocusMeteringResult> {
    @Override
    public void addListener(Runnable listener, Executor executor) {
      whenComplete((r, t) -> executor.execute(listener));
    }
  }
}
