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

/** Audio feedback of the batch scan mode (tones only, no audio files). */
public final class BatchFeedback {

  /** Called before a tone starts so the recognizer can be muted for that many milliseconds. */
  public interface MuteHook {
    void mute(long ms);
  }

  private static final int VOLUME = 80;
  private ToneGenerator tone;
  private final MuteHook hook;

  public BatchFeedback(MuteHook hook) {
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
    if (hook != null) hook.mute(durationMs + 300L);
    if (tone != null) tone.startTone(toneType, durationMs);
  }

  public void release() {
    if (tone != null) {
      tone.release();
      tone = null;
    }
  }
}
