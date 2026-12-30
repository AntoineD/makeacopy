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

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import java.io.File;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What the batch tests change of the app's state, and how they put it back: preferences, the inbox
 * folder ({@link FakeInboxDocumentsProvider}), scans and library files.
 */
public final class BatchTestEnv {

  private final Context context;
  private final PrefsSnapshot prefs;
  private final Set<String> formerScanIds;

  /** Snapshots and empties the preferences. Changes nothing else: {@link #useFakeInbox} does. */
  public BatchTestEnv(Context context) {
    this.context = context;
    prefs =
        PrefsSnapshot.takeAndClear(
            context,
            SettingsCatalog.PREFS_VOICE_BATCH,
            SettingsCatalog.PREFS_CROP,
            ExportPrefsHelper.PREFS_LOCATIONS,
            "export_options");
    formerScanIds = scanIds();
  }

  /** An empty, granted inbox, chosen as the app's folder; no OCR unless a test asks for it. */
  public void useFakeInbox() {
    control(FakeInboxDocumentsProvider.RESET, null);
    control(FakeInboxDocumentsProvider.GRANT, context.getPackageName());
    useInbox();
    exportOption("skip_ocr", true);
  }

  /**
   * Removes the scans added since the start and the files of the given library entries (the caller
   * deletes the entries themselves), empties the inbox and restores the preferences.
   */
  public void tearDown(Iterable<String> libraryIds) {
    try {
      for (String id : scanIds()) {
        if (!formerScanIds.contains(id)) RegistryCleaner.removeEntryAndFiles(context, id);
      }
      for (String id : libraryIds) {
        // the library's OCR text is in scans/<id>/
        RegistryCleaner.removeEntryAndFiles(context, id);
        new File(context.getFilesDir(), "scans_covers/" + id + ".jpg").delete();
      }
      control(FakeInboxDocumentsProvider.RESET, null);
    } finally {
      prefs.restore();
    }
  }

  /** The ids of the scans there were at the start. */
  public Set<String> formerScanIds() {
    return formerScanIds;
  }

  public Set<String> scanIds() {
    Set<String> ids = new HashSet<>();
    for (CompletedScan s : CompletedScansRegistry.get(context).listAllOrderedByDateDesc()) {
      ids.add(s.id());
    }
    return ids;
  }

  public void useInbox() {
    ExportPrefsHelper.setInboxUri(context, FakeInboxDocumentsProvider.treeUri().toString());
  }

  public void control(String method, String arg) {
    context
        .getContentResolver()
        .call(FakeInboxDocumentsProvider.AUTHORITY, method, arg, null);
  }

  public void exportOption(String key, boolean value) {
    context
        .getSharedPreferences("export_options", Context.MODE_PRIVATE)
        .edit()
        .putBoolean(key, value)
        .commit();
  }

  /** The inbox content, sorted by file name. */
  public Map<String, Uri> inbox() {
    Uri tree = FakeInboxDocumentsProvider.treeUri();
    Uri children =
        DocumentsContract.buildChildDocumentsUriUsingTree(tree, FakeInboxDocumentsProvider.ROOT_ID);
    Map<String, Uri> files = new TreeMap<>();
    try (Cursor c =
        context
            .getContentResolver()
            .query(
                children,
                new String[] {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME},
                null,
                null,
                null)) {
      while (c.moveToNext()) {
        files.put(
            c.getString(1), DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)));
      }
    }
    return files;
  }
}
