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
import static org.junit.Assert.assertTrue;

import de.schliweb.makeacopy.batch.BatchScanStateMachine.Action;
import de.schliweb.makeacopy.batch.BatchScanStateMachine.State;
import de.schliweb.makeacopy.voice.VoiceCommand;
import org.junit.Test;

public class BatchScanStateMachineTest {

  @Test
  public void scanCapturesAndBlocksFurtherScansUntilFinished() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.SCAN));
    assertEquals(State.CAPTURING, sm.getState());
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.SCAN));
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.REFAIS));
    sm.onCaptureFinished();
    assertEquals(State.IDLE, sm.getState());
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.SCAN));
  }

  @Test
  public void suiteAppendsLikeScanInIdleOnly() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.SUITE));
    assertEquals(State.CAPTURING, sm.getState());
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.SUITE));
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.SCAN));
    sm.onCaptureFinished();
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.SUITE));
    sm.onCaptureFinished();
    sm.onCommand(VoiceCommand.PAUSE);
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.SUITE));
    assertEquals(State.PAUSED, sm.getState());
  }

  @Test
  public void annuleAndRefais() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.UNDO, sm.onCommand(VoiceCommand.ANNULE));
    assertEquals(State.IDLE, sm.getState());
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.REFAIS));
    assertEquals(State.CAPTURING, sm.getState());
  }

  @Test
  public void pauseIgnoresEverythingButReprendsAndTermine() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.PAUSE, sm.onCommand(VoiceCommand.PAUSE));
    assertEquals(State.PAUSED, sm.getState());
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.SCAN));
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.ANNULE));
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.PAUSE));
    assertEquals(Action.RESUME, sm.onCommand(VoiceCommand.REPRENDS));
    assertEquals(State.IDLE, sm.getState());
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.SCAN));
  }

  @Test
  public void termineDuringCaptureWaitsForTheCapture() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.CAPTURE, sm.onCommand(VoiceCommand.SCAN));
    assertFalse(sm.isExitPending());
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.TERMINE));
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.TERMINE));
    assertTrue(sm.isExitPending());
    assertEquals(State.CAPTURING, sm.getState());
    assertTrue(sm.onCaptureFinished());
    assertFalse(sm.isExitPending());
    assertEquals(State.IDLE, sm.getState());
    assertFalse(sm.onCaptureFinished());
    assertEquals(Action.EXIT, sm.onCommand(VoiceCommand.TERMINE));
  }

  @Test
  public void captureFinishedWithoutExitRequestReportsNothing() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    sm.onCommand(VoiceCommand.SCAN);
    assertFalse(sm.onCaptureFinished());
  }

  @Test
  public void termineExitsFromEveryState() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.EXIT, sm.onCommand(VoiceCommand.TERMINE));
    sm.onCommand(VoiceCommand.PAUSE);
    assertEquals(Action.EXIT, sm.onCommand(VoiceCommand.TERMINE));
  }

  @Test
  public void reprendsWhenNotPausedAndNullAreIgnored() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    assertEquals(Action.NONE, sm.onCommand(VoiceCommand.REPRENDS));
    assertEquals(Action.NONE, sm.onCommand(null));
  }

  @Test
  public void pendingProcessingIsCountedAndNeverNegative() {
    BatchScanStateMachine sm = new BatchScanStateMachine();
    sm.onProcessingStarted();
    sm.onProcessingStarted();
    assertEquals(2, sm.getPending());
    sm.onProcessingFinished();
    sm.onProcessingFinished();
    sm.onProcessingFinished();
    assertEquals(0, sm.getPending());
  }
}
