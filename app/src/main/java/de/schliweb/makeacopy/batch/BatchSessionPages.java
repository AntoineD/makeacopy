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

import androidx.annotation.NonNull;
import java.io.File;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Ids of the pages of the running voice batch sessions, exported or not: "annule" can reopen an
 * exported document and needs its pages, which the journal no longer lists. Automatic cleanup must
 * keep them. In memory only (a session ends with its process), thread-safe.
 */
public final class BatchSessionPages {

  private static final Map<Object, Set<String>> OWNERS = new HashMap<>();

  private BatchSessionPages() {}

  /** Replaces the protected pages of {@code owner}. */
  public static synchronized void protect(@NonNull Object owner, @NonNull Collection<String> ids) {
    OWNERS.put(owner, new HashSet<>(ids));
  }

  public static synchronized void release(@NonNull Object owner) {
    OWNERS.remove(owner);
  }

  /**
   * Every page automatic cleanup must keep for the batch mode: those of the documents not exported
   * yet (the journal) and those of the running sessions.
   */
  @NonNull
  public static Set<String> protectedIds(@NonNull File filesDir) {
    Set<String> ids = BatchExportJournal.forFilesDir(filesDir).pageIds();
    ids.addAll(all());
    return ids;
  }

  /** False if a journal cannot be read: pages may then be unprotected. */
  public static boolean isProtectionComplete(@NonNull File filesDir) {
    return !BatchExportJournal.forFilesDir(filesDir).hasUnreadable();
  }

  /** The protected pages of all sessions (a copy). */
  @NonNull
  public static synchronized Set<String> all() {
    Set<String> ids = new HashSet<>();
    for (Set<String> s : OWNERS.values()) ids.addAll(s);
    return ids;
  }
}
