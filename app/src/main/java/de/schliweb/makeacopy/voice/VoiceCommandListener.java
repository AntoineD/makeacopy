/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.voice;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;
import org.vosk.android.StorageService;

/**
 * Offline French command recognition (Vosk, restricted grammar). Callbacks are delivered on the
 * main thread. Only final results ({@code onResult}) are turned into commands.
 */
public final class VoiceCommandListener {

  private static final String TAG = "VoiceCommandListener";
  private static final String MODEL_ASSET = "vosk-model-fr";
  private static final float SAMPLE_RATE = 16000f;

  public interface Callback {
    /** The model is loaded and the microphone is being listened to. */
    void onListening();

    void onCommand(VoiceCommand command);

    void onError(String message);
  }

  private final Context appContext;
  private final Callback callback;
  private final Handler main = new Handler(Looper.getMainLooper());

  private Model model;
  private Recognizer recognizer;
  private SpeechService speechService;
  private boolean starting;
  private boolean released;
  private long mutedUntil;
  private final Runnable unmute =
      () -> {
        if (speechService != null) speechService.setPause(false);
      };

  public VoiceCommandListener(Context context, Callback callback) {
    this.appContext = context.getApplicationContext();
    this.callback = callback;
  }

  /** Starts listening (loads the model on first use). No-op if already running. */
  public void start() {
    if (released || starting || speechService != null) return;
    if (model != null) {
      startRecognition();
      return;
    }
    starting = true;
    StorageService.unpack(
        appContext,
        MODEL_ASSET,
        "model",
        m -> {
          starting = false;
          if (released) {
            m.close();
            return;
          }
          model = m;
          startRecognition();
        },
        e -> {
          starting = false;
          callback.onError("Model: " + e.getMessage());
        });
  }

  private void startRecognition() {
    try {
      recognizer = new Recognizer(model, SAMPLE_RATE, VoiceCommand.GRAMMAR_JSON);
      speechService = new SpeechService(recognizer, SAMPLE_RATE);
      speechService.startListening(
          new RecognitionListener() {
            @Override
            public void onPartialResult(String hypothesis) {}

            @Override
            public void onResult(String hypothesis) {
              if (SystemClock.uptimeMillis() < mutedUntil) return;
              VoiceCommand c = VoiceCommand.parse(hypothesis);
              if (c != null) main.post(() -> callback.onCommand(c));
            }

            @Override
            public void onFinalResult(String hypothesis) {}

            @Override
            public void onError(Exception exception) {
              Log.w(TAG, "Recognition error", exception);
              callback.onError(String.valueOf(exception.getMessage()));
            }

            @Override
            public void onTimeout() {}
          });
      callback.onListening();
    } catch (IOException | RuntimeException e) {
      Log.w(TAG, "Cannot start recognition", e);
      stop();
      callback.onError(String.valueOf(e.getMessage()));
    }
  }

  /**
   * Mutes recognition for {@code ms} (tones, shutter) so the app does not hear itself. Overlapping
   * calls extend the mute.
   */
  public void pause(long ms) {
    if (speechService == null) return;
    long until = SystemClock.uptimeMillis() + ms;
    if (until > mutedUntil) mutedUntil = until;
    speechService.setPause(true);
    main.removeCallbacks(unmute);
    main.postDelayed(unmute, Math.max(0, mutedUntil - SystemClock.uptimeMillis()));
  }

  /** Stops the microphone; the model stays loaded for a later {@link #start()}. */
  public void stop() {
    main.removeCallbacks(unmute);
    mutedUntil = 0;
    if (speechService != null) {
      try {
        speechService.cancel();
        speechService.shutdown();
      } catch (RuntimeException e) {
        Log.w(TAG, "stop failed", e);
      }
      speechService = null;
    }
    if (recognizer != null) {
      recognizer.close();
      recognizer = null;
    }
  }

  /** Stops and frees the model. */
  public void shutdown() {
    released = true;
    stop();
    if (model != null) {
      model.close();
      model = null;
    }
  }
}
