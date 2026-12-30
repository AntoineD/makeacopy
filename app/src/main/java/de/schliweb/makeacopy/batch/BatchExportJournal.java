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
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Recovery journal of the voice batch scan mode: the documents (ordered lists of page scan ids)
 * whose pages are saved in the registry but which are not exported yet. It lets the next start
 * export what was lost when Android killed the process or an export failed. Persisted as one
 * atomically written JSON file. A file that cannot be read is moved aside ({@code .unreadable}), so
 * that it is not overwritten, and read again at each load.
 *
 * <p>Not thread-safe: use from the single processing (executor) thread only. The (de)serialization
 * and {@link #recover} are pure Java.
 */
public final class BatchExportJournal {

  private static final String TAG = "BatchExportJournal";
  private static final Gson GSON = new Gson();
  private static final TypeToken<List<List<String>>> TYPE = new TypeToken<>() {};
  private static final String UNREADABLE = ".unreadable";

  private final File file;
  // Id of the last page of the document that can still grow, next to the journal
  private final File openPageFile;
  // Set-aside files whose documents were loaded: deleted once a save has them
  private final List<File> merged = new ArrayList<>();
  private boolean unreadable;
  // The unreadable journal could not be moved aside: it must not be overwritten
  private boolean blocked;

  /**
   * @param file the journal file; its directory is created on demand
   */
  public BatchExportJournal(@NonNull File file) {
    this.file = file;
    this.openPageFile = new File(file.getParentFile(), "open_page.txt");
  }

  /** The journal of the app, {@code <filesDir>/batch/pending_documents.json}. */
  public static BatchExportJournal forFilesDir(@NonNull File filesDir) {
    return new BatchExportJournal(new File(new File(filesDir, "batch"), "pending_documents.json"));
  }

  // ---- file ----

  /**
   * The documents in the file, with those of a set-aside file that can be read again. An unreadable
   * file is moved aside and reported by {@link #takeUnreadable}.
   */
  @NonNull
  public List<List<String>> load() {
    merged.clear();
    blocked = false;
    List<List<String>> documents = new ArrayList<>();
    File movedTo = null;
    if (file.isFile()) {
      List<List<String>> read = read(file);
      if (read != null) {
        documents = read;
      } else {
        movedTo = freeAsideName();
        if (!file.renameTo(movedTo)) {
          Log.w(TAG, "cannot set aside the journal");
          blocked = true;
          unreadable = true;
          movedTo = null;
        }
      }
    }
    List<List<String>> older = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (List<String> doc : documents) ids.addAll(doc);
    for (File aside : asideFiles()) {
      List<List<String>> read = read(aside);
      if (read == null) {
        if (aside.equals(movedTo)) unreadable = true;
        continue;
      }
      merged.add(aside);
      for (List<String> doc : read) {
        doc.removeIf(id -> !ids.add(id));
        if (!doc.isEmpty()) older.add(doc);
      }
    }
    if (merged.isEmpty()) return documents;
    older.addAll(documents); // the open document stays last
    save(older);
    return older;
  }

  /** True once after {@link #load} set an unreadable journal aside (or could not). */
  public boolean takeUnreadable() {
    boolean result = unreadable;
    unreadable = false;
    return result;
  }

  /**
   * Ids of all pages in the files. Automatic cleanup must keep these pages: their documents are not
   * exported yet. May be called from any thread, on an instance of its own; changes nothing.
   */
  @NonNull
  public Set<String> pageIds() {
    Set<String> ids = new HashSet<>();
    List<File> files = asideFiles();
    files.add(file);
    for (File f : files) {
      List<List<String>> documents = f.isFile() ? read(f) : null;
      if (documents != null) documents.forEach(ids::addAll);
    }
    return ids;
  }

  /** True if a journal file cannot be read: {@link #pageIds} may then miss pages. */
  public boolean hasUnreadable() {
    List<File> files = asideFiles();
    files.add(file);
    return files.stream().anyMatch(f -> f.isFile() && read(f) == null);
  }

  private List<File> asideFiles() {
    List<File> files = new ArrayList<>();
    String prefix = file.getName() + UNREADABLE;
    File[] all = file.getParentFile().listFiles((dir, name) -> name.startsWith(prefix));
    if (all != null) {
      Arrays.sort(all);
      files.addAll(Arrays.asList(all));
    }
    return files;
  }

  private File freeAsideName() {
    File aside = new File(file.getPath() + UNREADABLE);
    for (int i = 2; aside.exists(); i++) aside = new File(file.getPath() + UNREADABLE + i);
    return aside;
  }

  /** The documents of a file, or {@code null} if it cannot be read or is damaged. */
  @Nullable
  private static List<List<String>> read(File file) {
    try {
      return parseOrNull(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    } catch (IOException e) {
      Log.w(TAG, "cannot read journal", e);
      return null;
    }
  }

  /**
   * Replaces the content (atomically); an empty list removes the file. Never throws.
   *
   * @return true if the content is on disk
   */
  public boolean save(@NonNull List<List<String>> documents) {
    if (blocked) return false;
    try {
      List<List<String>> clean = sanitize(documents);
      if (clean.isEmpty()) {
        if (file.exists() && !file.delete()) writeAtomically(file, "[]");
      } else {
        writeAtomically(file, serialize(clean));
      }
      merged.forEach(File::delete);
      merged.clear();
      return true;
    } catch (Throwable t) {
      Log.w(TAG, "cannot write journal", t);
      return false;
    }
  }

  /**
   * The id of the last page of the document that was still open at the last save, or {@code null}.
   * The last document of the journal is the open one only if it contains this id.
   */
  @Nullable
  public String loadOpenPage() {
    if (!openPageFile.isFile()) return null;
    try {
      String id =
          new String(Files.readAllBytes(openPageFile.toPath()), StandardCharsets.UTF_8).trim();
      return id.isEmpty() ? null : id;
    } catch (IOException e) {
      Log.w(TAG, "cannot read open page", e);
      return null;
    }
  }

  /** Records (atomically) or, with {@code null}, forgets the open page. Never throws. */
  public void saveOpenPage(@Nullable String id) {
    try {
      if (id == null) {
        if (openPageFile.exists() && !openPageFile.delete()) writeAtomically(openPageFile, "");
        return;
      }
      writeAtomically(openPageFile, id);
    } catch (Throwable t) {
      Log.w(TAG, "cannot write open page", t);
    }
  }

  private static void writeAtomically(File file, String content) throws IOException {
    File dir = file.getParentFile();
    if (dir != null && !dir.exists()) {
      //noinspection ResultOfMethodCallIgnored
      dir.mkdirs();
    }
    File tmp = new File(dir, file.getName() + ".tmp");
    try (FileOutputStream fos = new FileOutputStream(tmp)) {
      fos.write(content.getBytes(StandardCharsets.UTF_8));
      fos.flush();
      try {
        fos.getFD().sync();
      } catch (Throwable ignore) {
        // Best-effort; failure is non-critical
      }
    }
    // rename(2) replaces the old journal atomically; deleting it first would lose the pending
    // documents if the process died in between
    if (!tmp.renameTo(file)) {
      try (FileChannel in = new FileInputStream(tmp).getChannel();
          FileChannel out = new FileOutputStream(file).getChannel()) {
        long size = in.size();
        long pos = 0;
        while (pos < size) {
          pos += out.transferFrom(in, pos, size - pos);
        }
        out.force(true);
      }
      //noinspection ResultOfMethodCallIgnored
      tmp.delete();
    }
  }

  // ---- pure parts ----

  /** JSON of the documents (see {@link #sanitize}). */
  @NonNull
  static String serialize(@NonNull List<List<String>> documents) {
    return GSON.toJson(sanitize(documents), TYPE.getType());
  }

  /** The documents of a JSON text; empty for {@code null}, blank or corrupted text. */
  @NonNull
  static List<List<String>> parse(@Nullable String json) {
    List<List<String>> parsed = parseOrNull(json);
    return parsed == null ? new ArrayList<>() : parsed;
  }

  /** As {@link #parse}, but {@code null} when the text is not a journal. */
  @Nullable
  private static List<List<String>> parseOrNull(@Nullable String json) {
    if (json == null || json.isBlank()) return null;
    try {
      List<List<String>> parsed = GSON.fromJson(json, TYPE.getType());
      return parsed == null ? null : sanitize(parsed);
    } catch (Exception e) {
      Log.w(TAG, "corrupted journal", e);
      return null;
    }
  }

  /** Copy without {@code null} / blank ids and without documents left with no page. */
  @NonNull
  static List<List<String>> sanitize(@NonNull List<List<String>> documents) {
    List<List<String>> out = new ArrayList<>();
    for (List<String> doc : documents) {
      if (doc == null) continue;
      List<String> ids = new ArrayList<>();
      for (String id : doc) {
        if (id != null && !id.isBlank()) ids.add(id);
      }
      if (!ids.isEmpty()) out.add(ids);
    }
    return out;
  }

  /**
   * The documents with at least one page {@code known} rejects. While the registry index cannot be
   * trusted such a page may still exist, so these documents have to stay in the journal instead of
   * going through {@link #recover}, which drops unknown pages.
   */
  @NonNull
  public static List<List<String>> withUnknownPages(
      @NonNull List<List<String>> documents, @NonNull Predicate<String> known) {
    List<List<String>> out = new ArrayList<>();
    for (List<String> doc : documents) {
      if (!doc.stream().allMatch(known)) out.add(doc);
    }
    return out;
  }

  /** The failed documents so far followed by the documents from index {@code next} on. */
  private static List<List<String>> stillPending(
      List<List<String>> failed, List<List<String>> todo, int next) {
    List<List<String>> pending = new ArrayList<>(failed);
    pending.addAll(todo.subList(next, todo.size()));
    return pending;
  }

  /**
   * What {@link #recover} did.
   *
   * @param recovered documents exported
   * @param remaining the journal to keep: the documents whose export failed, reduced to the pages
   *     still known
   * @param missing pages of the journal that are gone, also those of dropped documents
   */
  public record Recovery(int recovered, List<List<String>> remaining, int missing) {}

  /**
   * Exports the documents of a journal. Pages are looked up with {@code resolve} ({@code null}:
   * gone, skipped); a document with no page left is dropped; {@code export} returns whether the
   * export succeeded. After each document {@code onProgress} gets what is still to recover (the
   * failed documents so far, then the ones not processed yet), to persist it at once.
   */
  public static <P> Recovery recover(
      @NonNull List<List<String>> documents,
      @NonNull Function<String, P> resolve,
      @NonNull Predicate<List<P>> export,
      @NonNull Consumer<List<List<String>>> onProgress) {
    int recovered = 0;
    int missing = 0;
    List<List<String>> remaining = new ArrayList<>();
    List<List<String>> todo = sanitize(documents);
    for (int i = 0; i < todo.size(); i++) {
      List<String> ids = todo.get(i);
      List<P> pages = new ArrayList<>();
      List<String> known = new ArrayList<>();
      for (String id : ids) {
        P page = resolve.apply(id);
        if (page != null) {
          pages.add(page);
          known.add(id);
        } else {
          missing++;
        }
      }
      if (pages.isEmpty()) {
        onProgress.accept(stillPending(remaining, todo, i + 1));
        continue;
      }
      boolean ok;
      try {
        ok = export.test(pages);
      } catch (RuntimeException e) {
        Log.w(TAG, "recovery export failed", e);
        ok = false;
      }
      if (ok) {
        recovered++;
      } else {
        remaining.add(known);
      }
      onProgress.accept(stillPending(remaining, todo, i + 1));
    }
    return new Recovery(recovered, remaining, missing);
  }
}
