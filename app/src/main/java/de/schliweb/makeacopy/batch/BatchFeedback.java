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

import android.media.AudioManager;
import android.media.ToneGenerator;
import java.util.function.LongConsumer;

/**
 * Audio feedback of the batch scan mode (tones only, no audio files). The hook receives the number
 * of milliseconds the recognizer should be muted before each tone.
 */
public final class BatchFeedback {

  /** Extra mute after a tone ends, so its tail is not heard by the recognizer. */
  public static final long TAIL_MARGIN_MS = 300;

  /** Mute duration while the camera shutter sounds. */
  public static final long SHUTTER_MUTE_MS = 1000;

  private static final int VOLUME = 80;
  private ToneGenerator tone;
  private final LongConsumer hook;

  public BatchFeedback(LongConsumer hook) {
    this.hook = hook;
    try {
      tone = new ToneGenerator(AudioManager.STREAM_MUSIC, VOLUME);
    } catch (RuntimeException e) {
      tone = null;
    }
  }

  /** Short beep: command understood. */
  public void understood() {
    play(ToneGenerator.TONE_PROP_BEEP, 120);
  }

  /** Double beep: page saved. */
  public void saved() {
    play(ToneGenerator.TONE_PROP_BEEP2, 350);
  }

  /** Low, long tone: failure. */
  public void error() {
    play(ToneGenerator.TONE_SUP_ERROR, 700);
  }

  private void play(int toneType, int durationMs) {
    if (hook != null) hook.accept(durationMs + TAIL_MARGIN_MS);
    if (tone != null) tone.startTone(toneType, durationMs);
  }

  public void release() {
    if (tone != null) {
      tone.release();
      tone = null;
    }
  }
}
