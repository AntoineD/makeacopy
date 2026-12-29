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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

  /**
   * One loader thread for all listeners. Each visit of the batch screen creates a new listener; if
   * the first one is still copying the model out of the assets, a second copy at the same time
   * would delete the files the first one is writing or loading.
   */
  private static final ExecutorService MODEL_LOADER =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "vosk-model-loader");
            t.setDaemon(true);
            return t;
          });

  /** True if the Vosk model was bundled into this build (see scripts/download_vosk_model_fr.sh). */
  public static boolean isModelBundled(Context context) {
    try (java.io.InputStream in = context.getAssets().open(MODEL_ASSET + "/uuid")) {
      return true;
    } catch (IOException e) {
      return false;
    }
  }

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
  private boolean stopRequested;
  private volatile boolean released; // also read by the loader thread
  private int generation; // bumped by stop(); drops commands queued before it
  private long unmuteAt;
  private final Runnable unmute =
      () -> {
        unmuteAt = 0;
        if (speechService != null) speechService.setPause(false);
      };

  public VoiceCommandListener(Context context, Callback callback) {
    this.appContext = context.getApplicationContext();
    this.callback = callback;
  }

  /** Starts listening (loads the model on first use). No-op if already running. */
  public void start() {
    if (released || speechService != null) return;
    stopRequested = false;
    if (starting) return; // model still unpacking; its callback honors stopRequested
    if (model != null) {
      startRecognition();
      return;
    }
    starting = true;
    MODEL_LOADER.execute(this::loadModel);
  }

  /** Loader thread: copies the model to the app storage if needed, loads it and reports on main. */
  private void loadModel() {
    if (released) return;
    try {
      String path = StorageService.sync(appContext, MODEL_ASSET, "model");
      if (released) return; // the copy is complete and stays for the next listener
      Model loaded = new Model(path);
      main.post(() -> onModelLoaded(loaded));
    } catch (IOException | RuntimeException | LinkageError e) {
      Log.w(TAG, "Cannot load the model", e);
      main.post(
          () -> {
            starting = false;
            // The screen may already use another listener, which this failure does not concern
            if (!released) callback.onError("Model: " + e.getMessage());
          });
    }
  }

  private void onModelLoaded(Model loaded) {
    starting = false;
    if (released) {
      loaded.close();
      return;
    }
    model = loaded;
    if (stopRequested) return; // stopped meanwhile: keep model, do not open the mic
    startRecognition();
  }

  private void startRecognition() {
    // Vosk posts its callbacks to the main thread, so one can still arrive after stop(): the
    // generation has to be the one of this session, not the one at the time of the callback.
    final int gen = generation;
    try {
      recognizer = new Recognizer(model, SAMPLE_RATE, VoiceCommand.GRAMMAR_JSON);
      speechService = new SpeechService(recognizer, SAMPLE_RATE);
      speechService.startListening(
          new RecognitionListener() {
            @Override
            public void onPartialResult(String hypothesis) {}

            @Override
            public void onResult(String hypothesis) {
              VoiceCommand c = VoiceCommand.parse(hypothesis);
              if (c == null) return;
              main.post(
                  () -> {
                    if (gen == generation) callback.onCommand(c);
                  });
            }

            @Override
            public void onFinalResult(String hypothesis) {}

            @Override
            public void onError(Exception exception) {
              Log.w(TAG, "Recognition error", exception);
              // Recognizer thread: tear down on main (stop() joins that thread), then report.
              main.post(
                  () -> {
                    if (gen != generation) return; // session already stopped
                    stop();
                    callback.onError(String.valueOf(exception.getMessage()));
                  });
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
    speechService.setPause(true);
    if (until <= unmuteAt) return; // an already scheduled unmute is later
    unmuteAt = until;
    main.removeCallbacks(unmute);
    main.postDelayed(unmute, ms);
  }

  /** Stops the microphone; the model stays loaded for a later {@link #start()}. */
  public void stop() {
    stopRequested = true;
    generation++;
    main.removeCallbacks(unmute);
    unmuteAt = 0;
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
