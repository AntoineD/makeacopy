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

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * A flat SAF tree (one root folder) for the batch export tests, in the style of {@code
 * StripExtensionDocumentsProvider} but with tree Uris and faithful display names.
 *
 * <p>Runs in the test APK's process: only framework classes may be used here, and the tests control
 * it through {@link #call} only.
 */
public class FakeInboxDocumentsProvider extends ContentProvider {

  public static final String AUTHORITY = "de.schliweb.makeacopy.test.fakeinbox.documents";
  public static final String ROOT_ID = "root";

  /** Grants the tree Uri to the package given as argument. */
  public static final String GRANT = "test:grant";

  /** Deletes all files and clears the failure settings. */
  public static final String RESET = "test:reset";

  /** Argument n: the n-th creation from now on and all later ones fail; 0 turns it off. */
  public static final String FAIL_CREATE_FROM = "test:failCreateFrom";

  /** Argument "true": deletions are refused. */
  public static final String REFUSE_DELETE = "test:refuseDelete";

  /** Argument "true": every query fails. */
  public static final String FAIL_QUERY = "test:failQuery";

  /** Equivalent to the hidden {@code DocumentsContract.EXTRA_URI}. */
  private static final String EXTRA_URI = "uri";

  private static final String DOC_PREFIX = "doc:";

  private final Map<String, String> mimeTypes = new HashMap<>();
  private File rootDir;
  private int failCreateFrom;
  private int creations;
  private boolean refuseDelete;
  private boolean failQuery;

  public static Uri treeUri() {
    return DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_ID);
  }

  @Override
  public boolean onCreate() {
    rootDir = new File(getContext().getCacheDir(), "fakeinbox-provider");
    rootDir.mkdirs();
    return true;
  }

  /** The file of a document id, existing or not. */
  private File file(String docId) {
    if (ROOT_ID.equals(docId)) return rootDir;
    return new File(rootDir, docId.substring(DOC_PREFIX.length()));
  }

  @Override
  public synchronized Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    if (failQuery) throw new IllegalStateException("query refused");
    MatrixCursor c =
        new MatrixCursor(
            projection != null
                ? projection
                : new String[] {
                  Document.COLUMN_DOCUMENT_ID,
                  Document.COLUMN_DISPLAY_NAME,
                  Document.COLUMN_MIME_TYPE,
                  Document.COLUMN_FLAGS,
                  Document.COLUMN_SIZE
                });
    if ("children".equals(uri.getLastPathSegment())) {
      File[] files = rootDir.listFiles();
      if (files != null) {
        for (File f : files) addRow(c, DOC_PREFIX + f.getName());
      }
    } else {
      // A missing document gives an empty cursor: it does not exist
      String docId = DocumentsContract.getDocumentId(uri);
      if (file(docId).exists()) addRow(c, docId);
    }
    return c;
  }

  private void addRow(MatrixCursor c, String docId) {
    File f = file(docId);
    boolean root = ROOT_ID.equals(docId);
    MatrixCursor.RowBuilder row = c.newRow();
    for (String col : c.getColumnNames()) {
      Object value = null;
      switch (col) {
        case Document.COLUMN_DOCUMENT_ID:
          value = docId;
          break;
        case Document.COLUMN_DISPLAY_NAME:
          value = f.getName();
          break;
        case Document.COLUMN_MIME_TYPE:
          value = mimeType(docId);
          break;
        case Document.COLUMN_FLAGS:
          value =
              root
                  ? Document.FLAG_DIR_SUPPORTS_CREATE
                  : Document.FLAG_SUPPORTS_WRITE
                      | Document.FLAG_SUPPORTS_DELETE
                      | Document.FLAG_SUPPORTS_RENAME;
          break;
        case Document.COLUMN_SIZE:
          value = f.length();
          break;
        default:
          break;
      }
      row.add(value);
    }
  }

  private String mimeType(String docId) {
    if (ROOT_ID.equals(docId)) return Document.MIME_TYPE_DIR;
    String mime = mimeTypes.get(docId);
    return mime != null ? mime : "application/octet-stream";
  }

  @Override
  public synchronized String getType(Uri uri) {
    String docId = DocumentsContract.getDocumentId(uri);
    return file(docId).exists() ? mimeType(docId) : null;
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return null;
  }

  @Override
  public int delete(Uri uri, String selection, String[] selectionArgs) {
    return 0;
  }

  @Override
  public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
    return 0;
  }

  @Override
  public synchronized ParcelFileDescriptor openFile(Uri uri, String mode)
      throws FileNotFoundException {
    String docId = DocumentsContract.getDocumentId(uri);
    File f = file(docId);
    if (!f.isFile()) throw new FileNotFoundException("Unknown docId: " + docId);
    int flags = ParcelFileDescriptor.parseMode(mode);
    if ("w".equals(mode)) flags |= ParcelFileDescriptor.MODE_TRUNCATE;
    return ParcelFileDescriptor.open(f, flags);
  }

  @SuppressWarnings("deprecation")
  @Override
  public synchronized Bundle call(String method, String arg, Bundle extras) {
    Uri uri = extras != null ? extras.<Uri>getParcelable(EXTRA_URI) : null;
    switch (method) {
      case GRANT:
        grant(arg);
        return Bundle.EMPTY;
      case RESET:
        File[] files = rootDir.listFiles();
        if (files != null) {
          for (File f : files) f.delete();
        }
        mimeTypes.clear();
        failCreateFrom = 0;
        creations = 0;
        refuseDelete = false;
        failQuery = false;
        return Bundle.EMPTY;
      case FAIL_CREATE_FROM:
        failCreateFrom = Integer.parseInt(arg);
        creations = 0;
        return Bundle.EMPTY;
      case REFUSE_DELETE:
        refuseDelete = Boolean.parseBoolean(arg);
        return Bundle.EMPTY;
      case FAIL_QUERY:
        failQuery = Boolean.parseBoolean(arg);
        return Bundle.EMPTY;
      case "android:createDocument":
        return uriResult(
            uri,
            create(
                extras.getString(Document.COLUMN_MIME_TYPE),
                extras.getString(Document.COLUMN_DISPLAY_NAME)));
      case "android:renameDocument":
        return uriResult(
            uri,
            rename(
                DocumentsContract.getDocumentId(uri),
                extras.getString(Document.COLUMN_DISPLAY_NAME)));
      case "android:deleteDocument":
        if (refuseDelete) throw new IllegalStateException("deletion refused");
        String docId = DocumentsContract.getDocumentId(uri);
        if (!file(docId).delete()) throw new IllegalStateException("cannot delete " + docId);
        mimeTypes.remove(docId);
        return Bundle.EMPTY;
      default:
        return super.call(method, arg, extras);
    }
  }

  private void grant(String packageName) {
    long token = Binder.clearCallingIdentity();
    try {
      getContext()
          .grantUriPermission(
              packageName,
              treeUri(),
              Intent.FLAG_GRANT_READ_URI_PERMISSION
                  | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                  | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
    } finally {
      Binder.restoreCallingIdentity(token);
    }
  }

  private static Bundle uriResult(Uri treeBased, String docId) {
    Bundle out = new Bundle();
    out.putParcelable(EXTRA_URI, DocumentsContract.buildDocumentUriUsingTree(treeBased, docId));
    return out;
  }

  /** Keeps the display name; a taken name gets a " (n)" suffix, never overwrites. */
  private String create(String mime, String displayName) {
    creations++;
    if (failCreateFrom > 0 && creations >= failCreateFrom) {
      throw new IllegalStateException("creation refused");
    }
    File f = new File(rootDir, displayName);
    try {
      for (int i = 1; !f.createNewFile(); i++) {
        f = new File(rootDir, displayName + " (" + i + ")");
      }
    } catch (IOException e) {
      throw new IllegalStateException("cannot create " + displayName, e);
    }
    String docId = DOC_PREFIX + f.getName();
    mimeTypes.put(docId, mime);
    return docId;
  }

  private String rename(String docId, String displayName) {
    File renamed = new File(rootDir, displayName);
    if (renamed.exists() || !file(docId).renameTo(renamed)) {
      throw new IllegalStateException("cannot rename " + docId);
    }
    String newId = DOC_PREFIX + displayName;
    mimeTypes.put(newId, mimeTypes.remove(docId));
    return newId;
  }
}
