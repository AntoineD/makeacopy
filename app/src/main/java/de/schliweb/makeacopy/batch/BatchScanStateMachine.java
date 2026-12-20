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

import de.schliweb.makeacopy.voice.VoiceCommand;

/**
 * Pure decision logic of the voice batch scan mode. Not thread-safe: use from the main thread.
 *
 * <p>Only the capture is exclusive (state {@link State#CAPTURING}); processing of earlier pages
 * continues in the background and is only counted here.
 */
public final class BatchScanStateMachine {

  public enum State {
    IDLE,
    CAPTURING,
    PAUSED
  }

  /** What the caller has to do after a command. */
  public enum Action {
    NONE,
    /** Capture a page and process it. */
    CAPTURE,
    /** Capture a page and append it to the open document (as {@link #CAPTURE} without one). */
    APPEND,
    /** Delete the last page. */
    UNDO,
    /** Capture a new page; the caller decides what it means (see {@code BatchDocumentStack}). */
    REDO,
    PAUSE,
    RESUME,
    EXIT
  }

  private State state = State.IDLE;
  private int pending;

  public State getState() {
    return state;
  }

  /** Number of pages captured but not yet fully processed. */
  public int getPending() {
    return pending;
  }

  /** Handles a command and returns the action to run ({@link Action#NONE} if ignored). */
  public Action onCommand(VoiceCommand command) {
    if (command == null) return Action.NONE;
    if (command == VoiceCommand.TERMINE) return Action.EXIT;
    switch (state) {
      case PAUSED:
        if (command == VoiceCommand.REPRENDS) {
          state = State.IDLE;
          return Action.RESUME;
        }
        return Action.NONE;
      case CAPTURING:
        return Action.NONE;
      case IDLE:
      default:
        switch (command) {
          case SCAN:
            state = State.CAPTURING;
            return Action.CAPTURE;
          case SUITE:
            state = State.CAPTURING;
            return Action.APPEND;
          case REFAIS:
            state = State.CAPTURING;
            return Action.REDO;
          case ANNULE:
            return Action.UNDO;
          case PAUSE:
            state = State.PAUSED;
            return Action.PAUSE;
          default:
            return Action.NONE;
        }
    }
  }

  /** The capture (shutter + image written) finished, successfully or not. */
  public void onCaptureFinished() {
    if (state == State.CAPTURING) state = State.IDLE;
  }

  public void onProcessingStarted() {
    pending++;
  }

  public void onProcessingFinished() {
    if (pending > 0) pending--;
  }
}
