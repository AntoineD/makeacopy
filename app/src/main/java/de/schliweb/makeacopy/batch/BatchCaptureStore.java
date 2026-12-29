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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * The page captures of the voice batch scan mode that wait to be processed, kept on disk so that
 * they survive a process death: the photo plus a small JSON sidecar with what the processing needs.
 * Captures created by this process are "live" (their task is in the queue) until {@link #done}; the
 * others found at a later start are the {@link #leftovers()}. A leftover that fails for a reason
 * that may pass is kept for a later start; one that keeps failing is moved to {@code set_aside},
 * never deleted. Next to the captures, the last corners detected are kept: the fallback of the
 * pages still to process. Pure Java.
 */
public final class BatchCaptureStore {

  private static final String TAG = "BatchCaptureStore";
  private static final String PHOTO = ".jpg";
  private static final String SIDECAR = ".json";
  private static final String TMP = ".tmp";

  private static final String SET_ASIDE = "set_aside";

  /** A capture processed this often without success is set aside: it may crash the app. */
  private static final int MAX_ATTEMPTS = 5;

  private static final Set<String> LIVE = ConcurrentHashMap.newKeySet();
  private static final AtomicLong COUNTER = new AtomicLong();

  /**
   * A capture left by an earlier process.
   *
   * @param attempts how often its recovery was started
   * @param fallback corners to use if none are detected, kept when its recovery was put off; or
   *     {@code null}
   */
  public record Entry(
      File photo,
      BatchDocumentStack.Request request,
      BatchScanSettings.CropSpec crop,
      int attempts,
      @Nullable double[][] fallback) {}

  /**
   * What the processing of a leftover gave.
   *
   * @param pageId scan id of the page, {@code null} on failure
   * @param definitive on failure: trying again cannot give a page
   * @param corners the fallback corners of the processing afterwards, or {@code null}
   */
  public record Result(@Nullable String pageId, boolean definitive, @Nullable double[][] corners) {}

  /**
   * What {@link #replay} did.
   *
   * @param documents the journal's documents with the replayed pages
   * @param lost captures that will not be turned into a page (any more)
   * @param waiting captures left for a later start
   */
  public record Replay(List<List<String>> documents, int lost, int waiting) {}

  private final File dir;

  public BatchCaptureStore(@NonNull File dir) {
    this.dir = dir;
  }

  /** The store of the app, {@code <filesDir>/batch/captures}. */
  public static BatchCaptureStore forFilesDir(@NonNull File filesDir) {
    return new BatchCaptureStore(new File(new File(filesDir, "batch"), "captures"));
  }

  /**
   * The scan id of the page made from a capture. Derived from the file name, so that a capture
   * whose page was saved before a kill is recognized, and processing it again replaces that page.
   */
  @NonNull
  public static String pageId(@NonNull File photo) {
    return UUID.nameUUIDFromBytes(photo.getName().getBytes(StandardCharsets.UTF_8)).toString();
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
    write(new Entry(photo, request, crop, 0, null));
  }

  /** Records that the processing of a leftover is about to start. @return the updated entry */
  @NonNull
  public Entry markAttempt(@NonNull Entry e) {
    Entry next = new Entry(e.photo(), e.request(), e.crop(), e.attempts() + 1, e.fallback());
    write(next);
    return next;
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
   * <p>A capture whose page is in the journal already is only deleted. A failure that may pass
   * stops the replay: that capture and all later ones stay, so that the pages keep their order.
   *
   * @param documents the journal
   * @param openPageId a page of the document that was open, to which "suite" may still append; it
   *     is the open one only if it is the last and contains this id
   * @param process makes a page of a capture, with the given corners as fallback (or {@code null})
   * @param deletePage deletes a page replaced by a retake
   * @param save persists the documents and the open page, after each capture
   */
  @NonNull
  public Replay replay(
      @NonNull List<List<String>> documents,
      @Nullable String openPageId,
      @NonNull BiFunction<Entry, double[][], Result> process,
      @NonNull Consumer<String> deletePage,
      @NonNull BiConsumer<List<List<String>>, String> save) {
    List<Entry> entries = uncommitted(documents);
    if (entries.isEmpty()) return new Replay(documents, 0, 0);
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
    List<List<String>> result = BatchExportJournal.sanitize(documents);
    boolean lastPageReplayed = false;
    int lost = 0;
    double[][] corners = loadCorners();
    boolean detected = false; // by this replay: newer than what was kept with a capture
    for (int i = 0; i < entries.size(); i++) {
      Entry e = entries.get(i);
      BatchDocumentStack.Kind kind = stack.plan(e.request());
      if (kind == BatchDocumentStack.Kind.REPLACE && !lastPageReplayed) {
        kind = BatchDocumentStack.Kind.APPEND;
      }
      String id = null;
      boolean definitive = false;
      if (e.attempts() < MAX_ATTEMPTS) {
        e = markAttempt(e);
        double[][] seed = !detected && e.fallback() != null ? e.fallback() : corners;
        try {
          Result r = process.apply(e, seed);
          id = r.pageId();
          definitive = r.definitive();
          if (r.corners() != null && !Arrays.deepEquals(r.corners(), seed)) {
            corners = r.corners();
            detected = true;
            saveCorners(corners); // before the capture they come from is deleted
          }
        } catch (RuntimeException ex) {
          Log.w(TAG, "leftover capture failed", ex);
        }
        if (id == null && !definitive && e.attempts() < MAX_ATTEMPTS) {
          List<Entry> waiting = entries.subList(i, entries.size());
          waiting.set(0, e); // with its counted attempt
          keepFallback(waiting, corners);
          return new Replay(result, lost, waiting.size());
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
      if (id == null && !definitive) setAside(e.photo());
      else done(e.photo());
    }
    return new Replay(result, lost, 0);
  }

  /**
   * Leaves the leftovers for a later start without processing them, when pages cannot be saved now;
   * as {@link #replay} does, deletes those the journal's documents already have.
   *
   * @return how many are waiting
   */
  public int defer(@NonNull List<List<String>> documents) {
    List<Entry> waiting = uncommitted(documents);
    keepFallback(waiting, loadCorners());
    return waiting.size();
  }

  /**
   * The leftovers whose page is not in the documents. The others were saved just before a kill and
   * are deleted here, also those behind a capture that stops the replay: their documents are
   * exported and leave the journal, after which they would be processed a second time.
   */
  private List<Entry> uncommitted(List<List<String>> documents) {
    Set<String> committed = new HashSet<>();
    for (List<String> doc : BatchExportJournal.sanitize(documents)) committed.addAll(doc);
    List<Entry> entries = new ArrayList<>();
    for (Entry e : leftovers()) {
      if (committed.contains(pageId(e.photo()))) done(e.photo());
      else entries.add(e);
    }
    return entries;
  }

  /** The next session replaces the corners file: waiting captures take the corners with them. */
  private void keepFallback(List<Entry> entries, @Nullable double[][] corners) {
    if (corners == null) return;
    for (Entry e : entries) {
      if (e.fallback() == null) {
        write(new Entry(e.photo(), e.request(), e.crop(), e.attempts(), corners));
      }
    }
  }

  /** Keeps a capture that cannot be processed, out of the way of the replay. */
  private void setAside(File photo) {
    File aside = new File(dir, SET_ASIDE);
    // The photo first: a kill in between leaves a sidecar alone, which is only tidied up. The other
    // way round, the photo would be deleted as never queued.
    if ((!aside.isDirectory() && !aside.mkdirs())
        || !photo.renameTo(new File(aside, photo.getName()))) {
      Log.w(TAG, "cannot set aside " + photo);
      return;
    }
    File sidecar = sidecar(photo);
    if (!sidecar.renameTo(new File(aside, sidecar.getName()))) {
      Log.w(TAG, "cannot set aside " + sidecar);
    }
  }

  // ---- fallback corners ----

  /** Not named like a capture, and outside their folder. */
  private File cornersFile() {
    return new File(dir.getParentFile(), "last_corners.json");
  }

  /** Records the last detected corners (normalized, four points). Never throws. */
  public void saveCorners(@NonNull double[][] corners) {
    try {
      writeAtomically(cornersFile(), toJson(corners).toString());
    } catch (Throwable t) {
      Log.w(TAG, "cannot write last corners", t);
    }
  }

  /** The corners of {@link #saveCorners}, or {@code null}. */
  @Nullable
  public double[][] loadCorners() {
    File file = cornersFile();
    if (!file.isFile()) return null;
    try {
      return fromJson(
          JsonParser.parseString(
                  new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
              .getAsJsonArray());
    } catch (Exception e) {
      Log.w(TAG, "unreadable last corners", e);
      return null;
    }
  }

  public void clearCorners() {
    delete(cornersFile());
  }

  private static JsonArray toJson(double[][] corners) {
    JsonArray flat = new JsonArray();
    for (double[] c : corners) {
      flat.add(c[0]);
      flat.add(c[1]);
    }
    return flat;
  }

  private static double[][] fromJson(JsonArray flat) {
    double[][] corners = new double[4][2];
    for (int i = 0; i < 8; i++) corners[i / 2][i % 2] = flat.get(i).getAsDouble();
    return corners;
  }

  private static void writeAtomically(File target, String content) throws IOException {
    File tmp = new File(target.getPath() + TMP);
    // No fsync: also written on the main thread, and only a process death is covered
    Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
    if (!tmp.renameTo(target)) throw new IOException("cannot rename " + tmp);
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
      if (corners != null) json.add("corners", toJson(corners));
      json.addProperty("attempts", e.attempts());
      if (e.fallback() != null) json.add("fallback", toJson(e.fallback()));
      writeAtomically(sidecar(e.photo()), json.toString());
    } catch (Throwable t) {
      Log.w(TAG, "cannot write capture sidecar", t);
    }
  }

  /** The entry of a sidecar; an unreadable one is returned at the limit, to be set aside. */
  private static Entry read(File photo) {
    try {
      JsonObject json =
          JsonParser.parseString(
                  new String(Files.readAllBytes(sidecar(photo).toPath()), StandardCharsets.UTF_8))
              .getAsJsonObject();
      double[][] corners = json.has("corners") ? fromJson(json.getAsJsonArray("corners")) : null;
      return new Entry(
          photo,
          BatchDocumentStack.Request.valueOf(json.get("request").getAsString()),
          new BatchScanSettings.CropSpec(
              BatchScanSettings.CropMode.valueOf(json.get("mode").getAsString()), corners),
          json.get("attempts").getAsInt(),
          json.has("fallback") ? fromJson(json.getAsJsonArray("fallback")) : null);
    } catch (Exception e) {
      Log.w(TAG, "unreadable capture sidecar", e);
      return new Entry(
          photo,
          BatchDocumentStack.Request.SUITE,
          new BatchScanSettings.CropSpec(BatchScanSettings.CropMode.AUTO, null),
          MAX_ATTEMPTS,
          null);
    }
  }

  private static void delete(File file) {
    if (file.exists() && !file.delete()) Log.w(TAG, "cannot delete " + file);
  }
}
