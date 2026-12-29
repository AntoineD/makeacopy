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

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.StorageService;

/**
 * Offline French command recognition (Vosk, restricted grammar). Callbacks are delivered on the
 * main thread. Only final results of an utterance are turned into commands.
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
  private Microphone microphone;
  private boolean starting;
  private boolean stopRequested;
  private volatile boolean released; // also read by the loader thread
  private int generation; // bumped by stop(); drops commands queued before it
  private long unmuteAt;
  private final Runnable unmute =
      () -> {
        unmuteAt = 0;
        if (microphone != null) microphone.setPause(false);
      };

  public VoiceCommandListener(Context context, Callback callback) {
    this.appContext = context.getApplicationContext();
    this.callback = callback;
  }

  /** Starts listening (loads the model on first use). No-op if already running. */
  public void start() {
    if (released || microphone != null) return;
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
    // Results are posted to the main thread, so one can still arrive after stop(): the generation
    // has to be the one of this session, not the one at the time of the callback.
    final int gen = generation;
    try {
      recognizer = new Recognizer(model, SAMPLE_RATE, VoiceCommand.GRAMMAR_JSON);
      recognizer.setWords(true); // per-word confidence, for the threshold and the log
      microphone =
          new Microphone(
              recognizer,
              hypothesis -> {
                VoiceCommand c = VoiceCommand.parse(hypothesis);
                // Only grammar words and [unk] can appear: no private speech is logged
                String heard = describe(hypothesis, c);
                if (heard != null) Log.i(TAG, heard);
                if (c == null) return;
                main.post(
                    () -> {
                      if (gen == generation) callback.onCommand(c);
                    });
              },
              // Microphone thread: tear down on main (stop() joins that thread), then report.
              message ->
                  main.post(
                      () -> {
                        if (gen != generation) return; // session already stopped
                        stop();
                        callback.onError(message);
                      }));
      microphone.start();
      callback.onListening();
    } catch (IOException | RuntimeException e) {
      // RuntimeException includes SecurityException (permission revoked)
      Log.w(TAG, "Cannot start recognition", e);
      stop();
      callback.onError(String.valueOf(e.getMessage()));
    }
  }

  /**
   * One log line for a Vosk final result, e.g. {@code heard: scan(0.98) -> SCAN}.
   *
   * @return the line, or {@code null} if nothing was heard or the JSON cannot be read
   */
  static String describe(String voskResultJson, VoiceCommand command) {
    try {
      JsonObject root = JsonParser.parseString(voskResultJson).getAsJsonObject();
      String text = root.get("text").getAsString().trim();
      if (text.isEmpty()) return null;
      StringBuilder line = new StringBuilder("heard:");
      if (root.has("result")) {
        for (JsonElement e : root.getAsJsonArray("result")) {
          JsonObject word = e.getAsJsonObject();
          line.append(
              String.format(
                  Locale.ROOT,
                  " %s(%.2f)",
                  word.get("word").getAsString(),
                  word.get("conf").getAsDouble()));
        }
      } else {
        line.append(' ').append(text);
      }
      return line.append(" -> ").append(command == null ? "ignored" : command.name()).toString();
    } catch (RuntimeException e) { // also covers a null or incomplete result
      return null;
    }
  }

  /**
   * Mutes recognition for {@code ms} (tones, shutter) so the app does not hear itself. Overlapping
   * calls extend the mute.
   */
  public void pause(long ms) {
    if (microphone == null) return;
    long until = SystemClock.uptimeMillis() + ms;
    microphone.setPause(true);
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
    if (microphone != null) {
      microphone.close(); // its thread is gone on return: the recognizer can be closed
      microphone = null;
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

  /**
   * Reads the microphone on its own thread and feeds the recognizer. Vosk's SpeechService is not
   * used because its thread throws an uncaught exception when the audio read fails, which kills the
   * app; here every failure is reported to the listener.
   */
  private static final class Microphone {

    private static final int CHUNK_SAMPLES = (int) (SAMPLE_RATE / 5); // 0.2 s

    private final AudioRecord record;
    private final Thread thread;
    private final Recognizer recognizer; // owned and closed by the caller
    private final Consumer<String> onResult;
    private final Consumer<String> onFailure;
    private volatile boolean stopped;
    private volatile boolean paused;
    private volatile boolean resetPending;

    /**
     * Opens the microphone and starts recording; {@link #start()} then starts reading. Nothing is
     * left open if this throws.
     */
    @SuppressLint("MissingPermission") // checked by BatchScanFragment before it starts listening
    Microphone(Recognizer recognizer, Consumer<String> onResult, Consumer<String> onFailure)
        throws IOException {
      this.recognizer = recognizer;
      this.onResult = onResult;
      this.onFailure = onFailure;
      int minBytes =
          AudioRecord.getMinBufferSize(
              (int) SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      record =
          new AudioRecord(
              MediaRecorder.AudioSource.VOICE_RECOGNITION,
              (int) SAMPLE_RATE,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              Math.max(minBytes, 2 * CHUNK_SAMPLES * Short.BYTES));
      boolean recording = false;
      try {
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
          throw new IOException("microphone not available");
        }
        record.startRecording();
        // Does not throw when another app holds the microphone
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
          throw new IOException("microphone not available");
        }
        recording = true;
      } finally {
        if (!recording) record.release();
      }
      thread = new Thread(this::listen, "voice-commands");
    }

    void start() {
      thread.start();
    }

    /** While paused, audio is still read, so that it does not pile up, and discarded. */
    void setPause(boolean pause) {
      // Set before unpausing, so the thread sees it with the first chunk it keeps
      if (!pause) resetPending = true;
      paused = pause;
    }

    private void listen() {
      short[] buffer = new short[CHUNK_SAMPLES];
      try {
        while (!stopped) {
          int n = record.read(buffer, 0, buffer.length);
          if (stopped) return;
          if (n < 0) {
            Log.w(TAG, "Audio read failed: " + n);
            onFailure.accept("error reading audio buffer (" + n + ")");
            return;
          }
          if (n == 0 || paused) continue;
          if (resetPending) {
            // Do not join what was said before a mute with what is said after it
            resetPending = false;
            recognizer.reset();
          }
          if (recognizer.acceptWaveForm(buffer, n)) onResult.accept(recognizer.getResult());
        }
      } catch (Throwable t) { // an uncaught one, native errors included, would kill the app
        if (stopped) return;
        Log.w(TAG, "Recognition error", t);
        onFailure.accept(String.valueOf(t.getMessage()));
      }
    }

    /**
     * Stops the thread and releases the microphone. The thread is finished on return, which the
     * caller relies on before it frees the native recognizer and model.
     */
    void close() {
      stopped = true;
      try {
        record.stop(); // makes a blocking read return at once
      } catch (RuntimeException e) {
        Log.w(TAG, "stop failed", e);
      }
      boolean interrupted = false;
      while (true) {
        try {
          thread.join();
          break;
        } catch (InterruptedException e) {
          interrupted = true; // giving up here would free memory the thread still uses
        }
      }
      if (interrupted) Thread.currentThread().interrupt();
      record.release();
    }
  }
}
