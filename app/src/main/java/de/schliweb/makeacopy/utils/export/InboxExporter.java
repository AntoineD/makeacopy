/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.utils.export;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.documentfile.provider.DocumentFile;
import de.schliweb.makeacopy.utils.infra.FileUtils;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Utility for exporting files into the configured Inbox directory using the Storage Access
 * Framework (SAF). The Inbox directory is a user-selected tree URI that is persisted across app
 * restarts.
 *
 * <p>This class handles automatic file naming with collision avoidance and validates that the
 * persisted URI permission is still valid before writing.
 */
public final class InboxExporter {

  private static final String TAG = "InboxExporter";

  private InboxExporter() {}

  /**
   * Builds a default file base name using the current date in {@code yyyy-MM-dd_scan} format.
   *
   * @return the base name without extension, e.g. {@code "2026-03-04_scan"}
   */
  @NonNull
  public static String buildInboxBaseName() {
    return buildInboxBaseName("date_scan");
  }

  /**
   * Builds a file base name according to the given template.
   *
   * <p>Supported templates:
   *
   * <ul>
   *   <li>{@code "date_scan"} → {@code 2026-03-04_scan}
   *   <li>{@code "date_time_scan"} → {@code 2026-03-04_143022_scan}
   *   <li>{@code "date_only"} → {@code 2026-03-04}
   * </ul>
   *
   * @param template the template identifier
   * @return the base name without extension
   */
  @NonNull
  public static String buildInboxBaseName(@NonNull String template) {
    java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneId.systemDefault());
    String date = now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd"));
    switch (template) {
      case "date_time_scan":
        String time = now.format(java.time.format.DateTimeFormatter.ofPattern("HHmmss"));
        return date + "_" + time + "_scan";
      case "date_only":
        return date;
      default: // "date_scan"
        return date + "_scan";
    }
  }

  /**
   * Resolves a unique file name inside the given directory by appending {@code _2}, {@code _3}, …
   * when a file with the same name already exists.
   *
   * <p>The directory is listed once, in a single query for the names only. Asking {@link
   * DocumentFile#findFile} per candidate listed the whole directory each time, so the n-th inbox
   * file of a day cost n listings of a folder that keeps growing.
   *
   * @param context context for the content resolver
   * @param directory the target directory
   * @param baseName the desired base name without extension (e.g. {@code "2026-03-04_scan"})
   * @param extension the file extension including the dot (e.g. {@code ".pdf"})
   * @return a unique file name such as {@code "2026-03-04_scan.pdf"} or {@code
   *     "2026-03-04_scan_2.pdf"}
   */
  @NonNull
  public static String resolveUniqueFileName(
      @NonNull Context context,
      @NonNull DocumentFile directory,
      @NonNull String baseName,
      @NonNull String extension) {
    return uniqueFileName(existingNamesOrEmpty(context, directory), baseName, extension);
  }

  /**
   * The first of {@code baseName + extension}, {@code baseName_2 + extension}, … that is not in
   * {@code taken}.
   */
  @VisibleForTesting
  @NonNull
  public static String uniqueFileName(
      @NonNull Set<String> taken, @NonNull String baseName, @NonNull String extension) {
    String candidate = baseName + extension;
    if (!taken.contains(candidate)) {
      return candidate;
    }
    for (int i = 2; i < 10000; i++) {
      candidate = baseName + "_" + i + extension;
      if (!taken.contains(candidate)) {
        return candidate;
      }
    }
    // Extremely unlikely fallback: use timestamp
    return baseName + "_" + System.currentTimeMillis() + extension;
  }

  /** The display names of the directory's children, in one query. */
  @NonNull
  private static Set<String> existingNames(
      @NonNull Context context, @NonNull DocumentFile directory) {
    Set<String> names = new HashSet<>();
    Uri dirUri = directory.getUri();
    Uri children =
        DocumentsContract.buildChildDocumentsUriUsingTree(
            dirUri, DocumentsContract.getDocumentId(dirUri));
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                children,
                new String[] {DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null,
                null,
                null)) {
      if (c != null) {
        while (c.moveToNext()) {
          String name = c.getString(0);
          if (name != null) names.add(name);
        }
      }
    }
    return names;
  }

  /**
   * As {@link #existingNames}, but empty when the folder cannot be listed: that alone must not fail
   * an export, the provider resolves name clashes itself.
   */
  @NonNull
  private static Set<String> existingNamesOrEmpty(
      @NonNull Context context, @NonNull DocumentFile directory) {
    try {
      return existingNames(context, directory);
    } catch (RuntimeException e) {
      Log.w(TAG, "Cannot list inbox directory", e);
      return new HashSet<>();
    }
  }

  /**
   * Chooses one base name for a numbered series {@code <base>_001<ext>} … {@code <base>_NNN<ext>}:
   * the first of {@code base}, {@code base_2}, {@code base_3}… under which no file of a series
   * exists, whatever its number, so that a series is never mixed with an earlier one.
   *
   * @param existing file names present in the directory
   * @param extension with the dot, e.g. {@code ".jpg"}
   */
  @NonNull
  public static String chooseSeriesBase(
      @NonNull Set<String> existing, @NonNull String base, @NonNull String extension) {
    for (int i = 1; i < 10000; i++) {
      String candidate = i == 1 ? base : base + "_" + i;
      Pattern series =
          Pattern.compile(Pattern.quote(candidate) + "_\\d{3,}" + Pattern.quote(extension));
      if (existing.stream().noneMatch(n -> series.matcher(n).matches())) return candidate;
    }
    return base + "_" + System.currentTimeMillis();
  }

  /**
   * The names in the inbox directory, to choose the names of several files with one listing. Empty
   * when it cannot be listed.
   */
  @NonNull
  public static Set<String> listInbox(@NonNull Context context, @NonNull Uri treeUri) {
    try {
      DocumentFile dir = DocumentFile.fromTreeUri(context, treeUri);
      if (dir != null) return existingNamesOrEmpty(context, dir);
    } catch (Exception e) {
      Log.w(TAG, "Cannot list inbox directory", e);
    }
    return new HashSet<>();
  }

  /**
   * Checks whether the persisted tree URI still has write permission.
   *
   * @param context application context
   * @param treeUri the persisted tree URI
   * @return {@code true} if the URI is accessible and writable
   */
  public static boolean hasValidPermission(@NonNull Context context, @NonNull Uri treeUri) {
    try {
      DocumentFile dir = DocumentFile.fromTreeUri(context, treeUri);
      return dir != null && dir.exists() && dir.canWrite();
    } catch (Exception e) {
      Log.w(TAG, "Permission check failed for inbox URI", e);
      return false;
    }
  }

  /**
   * Creates a new file in the Inbox directory with a unique name and returns its URI.
   *
   * @param context application context
   * @param treeUri the persisted tree URI of the Inbox directory
   * @param mimeType the MIME type of the file (e.g. {@code "application/pdf"})
   * @param baseName the desired base name without extension
   * @param extension the file extension including the dot (e.g. {@code ".pdf"})
   * @return the URI of the newly created file, or {@code null} on failure. Some providers strip the
   *     extension on creation; it is restored by a rename, so the Uri may differ from the one the
   *     file was created with
   */
  @Nullable
  public static Uri createFileInInbox(
      @NonNull Context context,
      @NonNull Uri treeUri,
      @NonNull String mimeType,
      @NonNull String baseName,
      @NonNull String extension) {
    return createFileInInbox(context, treeUri, mimeType, baseName, extension, null);
  }

  /**
   * As {@link #createFileInInbox(Context, Uri, String, String, String)}, with the unique name
   * chosen against {@code taken} (see {@link #listInbox}); {@code null} lists the directory now.
   */
  @Nullable
  public static Uri createFileInInbox(
      @NonNull Context context,
      @NonNull Uri treeUri,
      @NonNull String mimeType,
      @NonNull String baseName,
      @NonNull String extension,
      @Nullable Set<String> taken) {
    try {
      DocumentFile dir = DocumentFile.fromTreeUri(context, treeUri);
      if (dir == null || !dir.exists() || !dir.canWrite()) {
        Log.w(TAG, "Inbox directory not accessible");
        return null;
      }
      String fileName =
          taken == null
              ? resolveUniqueFileName(context, dir, baseName, extension)
              : uniqueFileName(taken, baseName, extension);
      DocumentFile newFile = dir.createFile(mimeType, fileName);
      if (newFile == null) {
        Log.w(TAG, "Failed to create file in inbox");
        return null;
      }
      Log.d(TAG, "Created inbox file: " + newFile.getUri());
      return FileUtils.ensureExtension(context, newFile.getUri(), extension);
    } catch (Exception e) {
      Log.e(TAG, "Error creating file in inbox", e);
      return null;
    }
  }
}
