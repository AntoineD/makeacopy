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

import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The page captures of the voice batch scan mode that wait to be processed, kept on disk so that
 * they survive a process death: the photo plus a small JSON sidecar with what the processing needs.
 * Captures created by this process are "live" (their task is in the queue) until {@link #done}; the
 * others found at a later start are the {@link #leftovers()}. Pure Java.
 */
public final class BatchCaptureStore {

  private static final String TAG = "BatchCaptureStore";
  private static final String PHOTO = ".jpg";
  private static final String SIDECAR = ".json";
  private static final String TMP = ".tmp";

  /** A capture processed this often without finishing is given up: it may crash the app. */
  private static final int MAX_ATTEMPTS = 2;

  private static final Set<String> LIVE = ConcurrentHashMap.newKeySet();
  private static final AtomicLong COUNTER = new AtomicLong();

  /**
   * A capture left by an earlier process.
   *
   * @param attempts how often its recovery was started
   */
  public record Entry(
      File photo,
      BatchDocumentStack.Request request,
      BatchScanSettings.CropSpec crop,
      int attempts) {}

  /**
   * What {@link #replay} did.
   *
   * @param documents the journal's documents with the replayed pages
   * @param lost captures that could not be turned into a page
   */
  public record Replay(List<List<String>> documents, int lost) {}

  private final File dir;

  public BatchCaptureStore(@NonNull File dir) {
    this.dir = dir;
  }

  /** The store of the app, {@code <filesDir>/batch/captures}. */
  public static BatchCaptureStore forFilesDir(@NonNull File filesDir) {
    return new BatchCaptureStore(new File(new File(filesDir, "batch"), "captures"));
  }

  /** A new, empty, live capture file; names sort in capture order. */
  @NonNull
  public File create() throws IOException {
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
    File file =
        new File(
            dir,
            String.format(
                Locale.ROOT,
                "%015d_%06d%s",
                System.currentTimeMillis(),
                COUNTER.getAndIncrement(),
                PHOTO));
    LIVE.add(file.getAbsolutePath()); // before it exists, so that it never looks left over
    if (!file.createNewFile()) throw new IOException("capture file exists: " + file);
    return file;
  }

  /**
   * Records what is needed to process the capture. Never throws: without it the page is still
   * processed from memory.
   */
  public void queued(
      @NonNull File photo,
      @NonNull BatchDocumentStack.Request request,
      @NonNull BatchScanSettings.CropSpec crop) {
    write(new Entry(photo, request, crop, 0));
  }

  /** Records that the processing of a leftover is about to start. */
  public void markAttempt(@NonNull Entry e) {
    write(new Entry(e.photo(), e.request(), e.crop(), e.attempts() + 1));
  }

  /** Deletes the capture (processed or discarded). */
  public void done(@NonNull File photo) {
    delete(photo);
    delete(sidecar(photo));
    delete(new File(sidecar(photo).getPath() + TMP));
    LIVE.remove(photo.getAbsolutePath()); // last: not live implies the files are gone
  }

  /** Forgets that this process created the capture, as a process death does (for tests). */
  static void forgetLive(@NonNull File photo) {
    LIVE.remove(photo.getAbsolutePath());
  }

  /**
   * The captures of earlier processes, in capture order. Deletes what is incomplete: photos without
   * sidecar (never queued) and sidecars without photo (already processed).
   */
  @NonNull
  public List<Entry> leftovers() {
    List<Entry> entries = new ArrayList<>();
    String[] names = dir.list();
    if (names == null) return entries;
    Arrays.sort(names);
    for (String name : names) {
      int end = name.indexOf(PHOTO);
      if (end < 0) continue;
      File photo = new File(dir, name.substring(0, end + PHOTO.length()));
      if (LIVE.contains(photo.getAbsolutePath())) continue;
      File sidecar = sidecar(photo);
      if (name.endsWith(TMP) || !photo.isFile() || !sidecar.isFile()) {
        delete(new File(dir, name));
      } else if (name.equals(photo.getName())) {
        entries.add(read(photo));
      }
    }
    return entries;
  }

  /**
   * Turns the leftovers into pages and sorts them into the documents of the journal, with the same
   * rules as during a session. One exception: a retake only replaces a page made by this replay.
   * What came before it in the session (a failed attempt, "annule") is not recorded, so it may have
   * been meant to add a page; a duplicate can be deleted by hand, a deleted good page is lost.
   *
   * @param documents the journal
   * @param openPageId a page of the document that was open, to which "suite" may still append; it
   *     is the open one only if it is the last and contains this id
   * @param process makes a page of a capture; returns its scan id, {@code null} on failure
   * @param deletePage deletes a page replaced by a retake
   * @param save persists the documents and the open page, after each capture
   */
  @NonNull
  public Replay replay(
      @NonNull List<List<String>> documents,
      @Nullable String openPageId,
      @NonNull Function<Entry, String> process,
      @NonNull Consumer<String> deletePage,
      @NonNull BiConsumer<List<List<String>>, String> save) {
    List<Entry> entries = leftovers();
    if (entries.isEmpty()) return new Replay(documents, 0);
    List<List<String>> others = BatchExportJournal.sanitize(documents);
    BatchDocumentStack<String, Object> stack = new BatchDocumentStack<>();
    if (openPageId != null
        && !others.isEmpty()
        && others.get(others.size() - 1).contains(openPageId)) {
      BatchDocumentStack.Kind kind = BatchDocumentStack.Kind.NEW;
      for (String id : others.remove(others.size() - 1)) {
        stack.commit(kind, id);
        kind = BatchDocumentStack.Kind.APPEND;
      }
    }
    List<List<String>> result = others;
    boolean lastPageReplayed = false;
    int lost = 0;
    for (Entry e : entries) {
      BatchDocumentStack.Kind kind = stack.plan(e.request());
      if (kind == BatchDocumentStack.Kind.REPLACE && !lastPageReplayed) {
        kind = BatchDocumentStack.Kind.APPEND;
      }
      String id = null;
      if (e.attempts() < MAX_ATTEMPTS) {
        markAttempt(e);
        try {
          id = process.apply(e);
        } catch (RuntimeException ex) {
          Log.w(TAG, "leftover capture failed", ex);
        }
      }
      String replaced = null;
      if (id == null) {
        stack.fail(kind);
        lost++;
      } else {
        replaced = stack.commit(kind, id).replaced();
        lastPageReplayed = true;
      }
      result = new ArrayList<>(others);
      for (BatchDocumentStack.Document<String, Object> d : stack.unexportedDocuments()) {
        result.add(d.pages());
      }
      save.accept(result, stack.appendTargetLastPage());
      if (replaced != null) deletePage.accept(replaced);
      done(e.photo());
    }
    return new Replay(result, lost);
  }

  private static File sidecar(File photo) {
    return new File(photo.getPath() + SIDECAR);
  }

  private void write(Entry e) {
    try {
      JsonObject json = new JsonObject();
      json.addProperty("request", e.request().name());
      json.addProperty("mode", e.crop().mode().name());
      double[][] corners = e.crop().fixedCorners();
      if (corners != null) {
        JsonArray flat = new JsonArray();
        for (double[] c : corners) {
          flat.add(c[0]);
          flat.add(c[1]);
        }
        json.add("corners", flat);
      }
      json.addProperty("attempts", e.attempts());
      File target = sidecar(e.photo());
      File tmp = new File(target.getPath() + TMP);
      // No fsync: written on the main thread, and only a process death is covered
      Files.write(tmp.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
      if (!tmp.renameTo(target)) throw new IOException("cannot rename " + tmp);
    } catch (Throwable t) {
      Log.w(TAG, "cannot write capture sidecar", t);
    }
  }

  /** The entry of a sidecar; an unreadable one is returned as given up, to be reported as lost. */
  private static Entry read(File photo) {
    try {
      JsonObject json =
          JsonParser.parseString(
                  new String(Files.readAllBytes(sidecar(photo).toPath()), StandardCharsets.UTF_8))
              .getAsJsonObject();
      double[][] corners = null;
      if (json.has("corners")) {
        JsonArray flat = json.getAsJsonArray("corners");
        corners = new double[4][2];
        for (int i = 0; i < 8; i++) corners[i / 2][i % 2] = flat.get(i).getAsDouble();
      }
      return new Entry(
          photo,
          BatchDocumentStack.Request.valueOf(json.get("request").getAsString()),
          new BatchScanSettings.CropSpec(
              BatchScanSettings.CropMode.valueOf(json.get("mode").getAsString()), corners),
          json.get("attempts").getAsInt());
    } catch (Exception e) {
      Log.w(TAG, "unreadable capture sidecar", e);
      return new Entry(
          photo,
          BatchDocumentStack.Request.SUITE,
          new BatchScanSettings.CropSpec(BatchScanSettings.CropMode.AUTO, null),
          MAX_ATTEMPTS);
    }
  }

  private static void delete(File file) {
    if (file.exists() && !file.delete()) Log.w(TAG, "cannot delete " + file);
  }
}
