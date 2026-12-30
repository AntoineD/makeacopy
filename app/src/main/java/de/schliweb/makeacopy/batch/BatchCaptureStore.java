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
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The page captures of the voice batch scan mode that wait to be processed, kept on disk so that
 * they survive a process death: the photo plus a small JSON sidecar with what the processing needs.
 * Captures created by this process are "live" (their task is in the queue) until {@link #done}; the
 * others found at a later start are the {@link #leftovers()}. A leftover that fails for a reason
 * that may pass is kept for a later start; one that keeps failing is moved to {@code set_aside},
 * never deleted. The sidecar also records the place of the page in the documents, as the id of the
 * page it follows, so that a page made late never lands in another document. Next to the captures,
 * the last corners detected are kept: the fallback of the pages still to process. Pure Java.
 */
public final class BatchCaptureStore {

  private static final String TAG = "BatchCaptureStore";
  private static final String PHOTO = ".jpg";
  private static final String SIDECAR = ".json";
  private static final String TMP = ".tmp";

  private static final String SET_ASIDE = "set_aside";

  /** The files of the store; CameraX writes its own temporary file in the same folder. */
  private static final Pattern OWN = Pattern.compile("\\d{15}_\\d{6}\\.jpg(\\.json(\\.tmp)?)?");

  // A CameraX file older than this process cannot be in use; the margin covers coarse file times
  private static final long STALE_BEFORE = System.currentTimeMillis() - 5000;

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
   * @param placed whether {@code follows} is known
   * @param follows id of the page (saved or still waiting) this one comes after; {@code null}: it
   *     starts a document
   * @param before id of a page made from a later capture that this one comes before, used when
   *     {@code follows} is gone
   */
  public record Entry(
      File photo,
      BatchDocumentStack.Request request,
      BatchScanSettings.CropSpec crop,
      int attempts,
      @Nullable double[][] fallback,
      boolean placed,
      @Nullable String follows,
      @Nullable String before) {

    Entry withAttempts(int n) {
      return new Entry(photo, request, crop, n, fallback, placed, follows, before);
    }

    Entry withFallback(double[][] corners) {
      return new Entry(photo, request, crop, attempts, corners, placed, follows, before);
    }

    Entry withPlace(
        BatchDocumentStack.Request r, @Nullable String newFollows, @Nullable String newBefore) {
      return new Entry(photo, r, crop, attempts, fallback, true, newFollows, newBefore);
    }
  }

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
   * @param held the documents a waiting capture has its place in: not to be exported yet
   */
  public record Replay(
      List<List<String>> documents, int lost, int waiting, List<List<String>> held) {}

  /** Where a capture goes: after a page, else before one, else (both null) in a new document. */
  private record Place(@Nullable String after, @Nullable String before) {}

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

  /**
   * A new, empty, live capture file with what is needed to process it; names sort in capture order.
   * The sidecar is written first: a photo must never be without it.
   *
   * @throws IOException if either cannot be written; nothing is left then
   */
  @NonNull
  public File create(
      @NonNull BatchDocumentStack.Request request, @NonNull BatchScanSettings.CropSpec crop)
      throws IOException {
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
    try {
      store(new Entry(file, request, crop, 0, null, false, null, null));
      if (!file.createNewFile()) throw new IOException("capture file exists: " + file);
    } catch (IOException | RuntimeException e) {
      done(file);
      throw e;
    }
    return file;
  }

  /** Records that the processing of a leftover is about to start. @return the updated entry */
  @NonNull
  public Entry markAttempt(@NonNull Entry e) {
    Entry next = e.withAttempts(e.attempts() + 1);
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

  /**
   * Gives up a capture of this process without deleting it: the next start of the batch screen
   * processes it like a leftover. Only for a capture whose photo is completely written.
   */
  public void keepForRetry(@NonNull File photo) {
    LIVE.remove(photo.getAbsolutePath());
  }

  /**
   * {@link #keepForRetry} with the place of the page, written before the capture stops being live.
   *
   * @param follows id of the page it comes after, {@code null}: it starts a document
   */
  public void keep(@NonNull File photo, @Nullable String follows) {
    Entry e = read(photo);
    // An unreadable sidecar is left as it is, for the recovery to set aside
    if (e.attempts() < MAX_ATTEMPTS) write(e.withPlace(e.request(), follows, null));
    keepForRetry(photo);
  }

  /**
   * The captures no longer live, in capture order. Deletes what is incomplete: empty photos
   * (nothing was shot) and sidecars without photo (already processed). A photo without sidecar is
   * set aside.
   */
  @NonNull
  public List<Entry> leftovers() {
    List<Entry> entries = new ArrayList<>();
    String[] names = dir.list();
    if (names == null) return entries;
    Arrays.sort(names);
    for (String name : names) {
      if (name.startsWith("CameraX")) {
        File temp = new File(dir, name);
        if (temp.lastModified() < STALE_BEFORE) delete(temp); // left by a kill
        continue;
      }
      if (!OWN.matcher(name).matches()) continue;
      File photo = new File(dir, name.substring(0, name.indexOf(PHOTO) + PHOTO.length()));
      if (LIVE.contains(photo.getAbsolutePath())) continue;
      if (name.endsWith(TMP) || !photo.isFile()) {
        delete(new File(dir, name));
      } else if (!name.equals(photo.getName())) {
        continue; // the sidecar goes with its photo
      } else if (photo.length() == 0) {
        delete(sidecar(photo));
        delete(photo);
      } else if (!sidecar(photo).isFile()) {
        setAside(photo);
      } else {
        entries.add(read(photo));
      }
    }
    return entries;
  }

  /**
   * Turns the leftovers into pages and puts each at its place in the documents of the journal:
   * right after the page it follows. If that capture is still waiting or gave no page, its own
   * place is taken; if nothing is left of it, a new document. A retake only replaces a page made by
   * this replay (one saved before may be a good page), and makes a waiting capture it retakes
   * redundant.
   *
   * <p>A capture whose page is in the journal already is only deleted. After a failure that may
   * pass the capture stays and the others are processed. A failed save ends the replay: the
   * documents stay as before that capture, and the rest waits.
   *
   * @param documents the journal
   * @param openPageId a page of the document that was open, after which the captures not placed yet
   *     go on; it is the open one only if it is the last and contains this id
   * @param process makes a page of a capture, with the given corners as fallback (or {@code null})
   * @param deletePage deletes a page replaced by a retake
   * @param save persists the documents and the open page, after each capture; false if the
   *     documents could not be written
   */
  @NonNull
  public Replay replay(
      @NonNull List<List<String>> documents,
      @Nullable String openPageId,
      @NonNull BiFunction<Entry, double[][], Result> process,
      @NonNull Consumer<String> deletePage,
      @NonNull BiPredicate<List<List<String>>, String> save) {
    List<Entry> entries = uncommitted(documents);
    if (entries.isEmpty()) return new Replay(documents, 0, 0, List.of());
    List<List<String>> result = BatchExportJournal.sanitize(documents);
    // Once every place is written, the open page must not attract later captures
    String open = place(entries, result, openPageId) ? null : openPageId;
    save.test(result, open);
    Map<String, Entry> unfinished = new LinkedHashMap<>(); // by page id, in capture order
    for (Entry e : entries) unfinished.put(pageId(e.photo()), e);
    Set<String> made = new HashSet<>();
    int lost = 0;
    double[][] corners = loadCorners();
    boolean detected = false; // by this replay: newer than what was kept with a capture
    for (String own : new ArrayList<>(unfinished.keySet())) {
      Entry e = unfinished.get(own);
      if (e == null) continue;
      String id = null;
      boolean definitive = false;
      if (e.attempts() < MAX_ATTEMPTS) {
        e = markAttempt(e);
        unfinished.put(own, e); // a capture left waiting keeps its counted attempt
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
          // The next session replaces the corners file
          if (e.fallback() == null && corners != null) {
            e = e.withFallback(corners);
            write(e);
            unfinished.put(own, e);
          }
          continue;
        }
      }
      List<List<String>> next = BatchExportJournal.sanitize(result);
      Place place = null;
      String replaced = null;
      Entry retaken = null;
      if (id != null) {
        place = resolve(e, next, unfinished);
        String follows = e.follows();
        if (e.request() == BatchDocumentStack.Request.REFAIS && follows != null) {
          if (made.contains(follows) && contains(next, follows)) replaced = follows;
          else if (!contains(next, follows)) retaken = unfinished.get(follows);
        }
        insert(next, id, place, replaced);
        // Before the save: harmless if that fails, and nothing can be lost after it
        if (place.after() == null) markBefore(e, id, unfinished);
      }
      // Without the journal the page would be unknown once its photo is gone
      if (!save.test(next, open)) return stop(result, lost, unfinished, corners);
      result = next;
      unfinished.remove(own);
      if (id == null) {
        lost++;
        handOver(e, unfinished);
        if (definitive) done(e.photo());
        else setAside(e.photo());
        continue;
      }
      made.add(id);
      if (replaced != null) {
        redirect(replaced, id, unfinished, null);
        deletePage.accept(replaced);
      } else if (place.after() != null) {
        // Later captures that follow the same page come after this one
        redirect(place.after(), id, unfinished, e.photo().getName());
      }
      if (retaken != null) {
        String retakenId = pageId(retaken.photo());
        unfinished.remove(retakenId);
        redirect(retakenId, id, unfinished, null);
        done(retaken.photo()); // first: a kill in between leaves the retake, which is only deleted
      }
      done(e.photo());
    }
    return new Replay(result, lost, unfinished.size(), held(result, unfinished));
  }

  /** Ends a replay early: what is unfinished stays for a later start. */
  private Replay stop(
      List<List<String>> documents,
      int lost,
      Map<String, Entry> unfinished,
      @Nullable double[][] corners) {
    keepFallback(unfinished.values(), corners);
    return new Replay(documents, lost, unfinished.size(), held(documents, unfinished));
  }

  /**
   * Gives the captures not placed yet their place, in capture order: "scan" starts a document,
   * "suite" and "refais" follow the capture before them, the first one the open document.
   *
   * @return false if a place could not be written
   */
  private boolean place(
      List<Entry> entries, List<List<String>> documents, @Nullable String openPageId) {
    String previous = null;
    if (openPageId != null && !documents.isEmpty()) {
      List<String> last = documents.get(documents.size() - 1);
      if (last.contains(openPageId)) previous = last.get(last.size() - 1);
    }
    List<Entry> placed = new ArrayList<>();
    for (int i = 0; i < entries.size(); i++) {
      Entry e = entries.get(i);
      if (e.placed()) continue;
      String follows = e.request() == BatchDocumentStack.Request.SCAN ? null : previous;
      e = e.withPlace(e.request(), follows, null);
      entries.set(i, e);
      placed.add(e);
      previous = pageId(e.photo());
    }
    // Last first: after a kill the unwritten ones are the earliest, which get the same places again
    for (int i = placed.size() - 1; i >= 0; i--) {
      try {
        store(placed.get(i));
      } catch (IOException ex) {
        Log.w(TAG, "cannot write capture sidecar", ex);
        return false;
      }
    }
    return true;
  }

  private static boolean contains(List<List<String>> documents, @Nullable String id) {
    return id != null && documents.stream().anyMatch(d -> d.contains(id));
  }

  private static Place resolve(
      Entry e, List<List<String>> documents, Map<String, Entry> unfinished) {
    Set<String> seen = new HashSet<>();
    String after = e.follows();
    String before = contains(documents, e.before()) ? e.before() : null;
    while (after != null && !contains(documents, after)) {
      Entry waiting = unfinished.get(after);
      if (waiting == null || !seen.add(after)) return new Place(null, before);
      if (before == null && contains(documents, waiting.before())) before = waiting.before();
      after = waiting.follows();
    }
    return new Place(after, before);
  }

  private static void insert(
      List<List<String>> documents, String id, Place place, @Nullable String replaced) {
    String anchor =
        replaced != null ? replaced : place.after() != null ? place.after() : place.before();
    for (List<String> doc : documents) {
      int at = anchor == null ? -1 : doc.indexOf(anchor);
      if (at < 0) continue;
      if (replaced != null) doc.set(at, id);
      else doc.add(place.after() != null ? at + 1 : at, id);
      return;
    }
    documents.add(new ArrayList<>(List.of(id)));
  }

  /**
   * A page was made with no page before it, while captures it follows are still waiting: they
   * belong before it.
   */
  private void markBefore(Entry e, String id, Map<String, Entry> unfinished) {
    Set<String> seen = new HashSet<>();
    String key = e.follows();
    while (key != null && seen.add(key)) {
      Entry waiting = unfinished.get(key);
      if (waiting == null) return;
      Entry marked = waiting.withPlace(waiting.request(), waiting.follows(), id);
      write(marked);
      unfinished.put(key, marked);
      key = waiting.follows();
    }
  }

  /**
   * {@code gone} gave no page: the captures that follow it take its place. A retake of it has no
   * page to replace, unless it was a retake itself.
   */
  private void handOver(Entry gone, Map<String, Entry> unfinished) {
    String id = pageId(gone.photo());
    for (Map.Entry<String, Entry> m : unfinished.entrySet()) {
      Entry f = m.getValue();
      if (!id.equals(f.follows())) continue;
      BatchDocumentStack.Request request =
          gone.request() == BatchDocumentStack.Request.REFAIS ? f.request() : added(f.request());
      Entry next =
          f.withPlace(request, gone.follows(), f.before() != null ? f.before() : gone.before());
      write(next);
      m.setValue(next);
    }
  }

  /**
   * The captures that follow the page {@code from} now follow {@code to}, and are added after it
   * rather than replace it.
   *
   * @param later only those captured after the photo of this name, or {@code null} for all
   */
  private void redirect(
      String from, String to, Map<String, Entry> unfinished, @Nullable String later) {
    for (Map.Entry<String, Entry> m : unfinished.entrySet()) {
      Entry f = m.getValue();
      // Capture file names sort in capture order
      if (later != null && f.photo().getName().compareTo(later) < 0) continue;
      boolean follows = from.equals(f.follows());
      boolean before = from.equals(f.before());
      if (!follows && !before) continue;
      Entry next =
          f.withPlace(
              follows ? added(f.request()) : f.request(),
              follows ? to : f.follows(),
              before ? to : f.before());
      write(next);
      m.setValue(next);
    }
  }

  private static BatchDocumentStack.Request added(BatchDocumentStack.Request request) {
    return request == BatchDocumentStack.Request.REFAIS
        ? BatchDocumentStack.Request.SUITE
        : request;
  }

  /** The documents a waiting capture will go into. */
  private static List<List<String>> held(
      List<List<String>> documents, Map<String, Entry> unfinished) {
    Set<String> anchors = new HashSet<>();
    for (Entry e : unfinished.values()) {
      Place p = resolve(e, documents, unfinished);
      anchors.add(p.after() != null ? p.after() : p.before());
    }
    List<List<String>> held = new ArrayList<>();
    for (List<String> doc : documents) {
      if (doc.stream().anyMatch(anchors::contains)) held.add(doc);
    }
    return held;
  }

  /**
   * Leaves the leftovers for a later start without processing them, when pages cannot be saved now;
   * as {@link #replay} does, places them and deletes those the journal's documents already have.
   */
  @NonNull
  public Replay defer(@NonNull List<List<String>> documents, @Nullable String openPageId) {
    List<Entry> waiting = uncommitted(documents);
    List<List<String>> docs = BatchExportJournal.sanitize(documents);
    place(waiting, docs, openPageId);
    keepFallback(waiting, loadCorners());
    Map<String, Entry> unfinished = new LinkedHashMap<>();
    for (Entry e : waiting) unfinished.put(pageId(e.photo()), e);
    return new Replay(documents, 0, waiting.size(), held(docs, unfinished));
  }

  /**
   * The leftovers whose page is not in the documents. The others were saved just before a kill and
   * are deleted here: their documents are exported and leave the journal, after which they would be
   * processed a second time.
   */
  private List<Entry> uncommitted(List<List<String>> documents) {
    Set<String> committed = new HashSet<>();
    for (List<String> doc : BatchExportJournal.sanitize(documents)) committed.addAll(doc);
    Map<String, Entry> entries = new LinkedHashMap<>();
    List<Entry> saved = new ArrayList<>();
    for (Entry e : leftovers()) {
      if (committed.contains(pageId(e.photo()))) saved.add(e);
      else entries.put(pageId(e.photo()), e);
    }
    for (Entry e : saved) {
      // A saved retake of a capture that was still waiting made that one redundant
      if (e.request() == BatchDocumentStack.Request.REFAIS && e.follows() != null) {
        Entry retaken = entries.remove(e.follows());
        if (retaken != null) done(retaken.photo());
      }
      done(e.photo());
    }
    return new ArrayList<>(entries.values());
  }

  /** The next session replaces the corners file: waiting captures take the corners with them. */
  private void keepFallback(Collection<Entry> entries, @Nullable double[][] corners) {
    if (corners == null) return;
    for (Entry e : entries) {
      if (e.fallback() == null) write(e.withFallback(corners));
    }
  }

  /** Keeps a capture that cannot be processed, out of the way of the replay. */
  private void setAside(File photo) {
    File aside = new File(dir, SET_ASIDE);
    // The photo first: a kill in between leaves a sidecar alone, which is only tidied up. The other
    // way round, the photo would lose what is needed to process it.
    if ((!aside.isDirectory() && !aside.mkdirs())
        || !photo.renameTo(new File(aside, photo.getName()))) {
      Log.w(TAG, "cannot set aside " + photo);
      return;
    }
    File sidecar = sidecar(photo);
    if (sidecar.isFile() && !sidecar.renameTo(new File(aside, sidecar.getName()))) {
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

  /** Rewrites a sidecar; only logs a failure, the former one stays. */
  private void write(Entry e) {
    try {
      store(e);
    } catch (Throwable t) {
      Log.w(TAG, "cannot write capture sidecar", t);
    }
  }

  private void store(Entry e) throws IOException {
    JsonObject json = new JsonObject();
    json.addProperty("request", e.request().name());
    json.addProperty("mode", e.crop().mode().name());
    double[][] corners = e.crop().fixedCorners();
    if (corners != null) json.add("corners", toJson(corners));
    BatchScanSettings.Aspect aspect = e.crop().aspect();
    if (aspect != null) {
      JsonObject a = new JsonObject();
      a.addProperty("original", aspect.original());
      if (aspect.ratio() != null) a.addProperty("ratio", aspect.ratio());
      json.add("aspect", a);
    }
    json.addProperty("attempts", e.attempts());
    if (e.fallback() != null) json.add("fallback", toJson(e.fallback()));
    json.addProperty("placed", e.placed());
    if (e.follows() != null) json.addProperty("follows", e.follows());
    if (e.before() != null) json.addProperty("before", e.before());
    writeAtomically(sidecar(e.photo()), json.toString());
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
              BatchScanSettings.CropMode.valueOf(json.get("mode").getAsString()),
              corners,
              readAspect(json)),
          json.get("attempts").getAsInt(),
          json.has("fallback") ? fromJson(json.getAsJsonArray("fallback")) : null,
          json.has("placed") && json.get("placed").getAsBoolean(),
          json.has("follows") ? json.get("follows").getAsString() : null,
          json.has("before") ? json.get("before").getAsString() : null);
    } catch (Exception e) {
      Log.w(TAG, "unreadable capture sidecar", e);
      return new Entry(
          photo,
          BatchDocumentStack.Request.SUITE,
          new BatchScanSettings.CropSpec(BatchScanSettings.CropMode.AUTO, null),
          MAX_ATTEMPTS,
          null,
          true,
          null,
          null);
    }
  }

  /** {@code null} for a sidecar written before the aspect ratio was recorded. */
  @Nullable
  private static BatchScanSettings.Aspect readAspect(JsonObject json) {
    if (!json.has("aspect")) return null;
    JsonObject a = json.getAsJsonObject("aspect");
    return new BatchScanSettings.Aspect(
        a.get("original").getAsBoolean(), a.has("ratio") ? a.get("ratio").getAsDouble() : null);
  }

  private static void delete(File file) {
    if (file.exists() && !file.delete()) Log.w(TAG, "cannot delete " + file);
  }
}
