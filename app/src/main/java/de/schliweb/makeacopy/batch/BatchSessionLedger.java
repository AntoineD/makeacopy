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
import androidx.annotation.Nullable;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * When may a photo be deleted: the bookkeeping of one batch session over the recovery journal and
 * the waiting captures. A photo goes only once its page is in the journal, or when no page can ever
 * be made of it, or when a retake or a deletion made it redundant.
 *
 * <p>Not thread-safe: use from the single processing (executor) thread only. Plain Java.
 */
public final class BatchSessionLedger {

  // Documents not exported yet, for recovery after a process death
  private final BatchExportJournal journal;
  private final BatchCaptureStore captures;
  // Documents of an earlier run whose recovery export failed: kept in the journal
  private List<List<String>> recoveryFailed = new ArrayList<>();
  // Photos of saved pages the journal does not have yet (it could not be written)
  private final List<File> unjournaled = new ArrayList<>();
  // Photos kept for the next start that a following "refais" would make redundant
  private final List<File> keptForRetry = new ArrayList<>();
  // Page id of the photo kept by the attempt just before this one, or null
  private String lastKept;
  // The pipeline's fallback corners as last written to the store
  private double[][] savedCorners;
  // Identifies this session in BatchSessionPages
  private final Object sessionToken = new Object();

  public BatchSessionLedger(
      @NonNull BatchExportJournal journal, @NonNull BatchCaptureStore captures) {
    this.journal = journal;
    this.captures = captures;
  }

  BatchExportJournal journal() {
    return journal;
  }

  /** A page request is carried out, or failed. */
  public void requestStarted(@NonNull BatchDocumentStack.Request request) {
    if (request != BatchDocumentStack.Request.REFAIS) keptForRetry.clear(); // another page is meant
  }

  /**
   * After "annule": the photos kept so far are no longer what a "refais" would replace (they stay),
   * nor what the next page comes after.
   */
  public void forgetKept() {
    keptForRetry.clear();
    lastKept = null;
  }

  /** A request that took no photo, and so is what the next one comes after. */
  public void noPageTaken() {
    lastKept = null;
  }

  /** The page of this photo is saved: the photo goes once {@link #sync} has written the journal. */
  public void pageSaved(@NonNull File photo) {
    lastKept = null;
    unjournaled.add(photo);
  }

  /** The retake is saved: the earlier photos of this page must not add it again. */
  public void retakeSaved() {
    keptForRetry.forEach(captures::done);
    keptForRetry.clear();
  }

  /**
   * No page was made of this photo.
   *
   * @param definitive trying again cannot give one; else the photo is kept for the next start
   * @param meantAfter last page of the document the page was meant for (the page a retake would
   *     have replaced), {@code null} if it was to start one
   * @return true if the photo was kept
   */
  public boolean pageFailed(
      @NonNull File photo,
      boolean definitive,
      @NonNull BatchDocumentStack.Request request,
      @Nullable String meantAfter) {
    if (definitive) {
      lastKept = null;
      captures.done(photo);
      return false;
    }
    // The page before it may be a kept photo itself, which the documents do not show
    boolean followsKept = lastKept != null && request != BatchDocumentStack.Request.SCAN;
    captures.keep(photo, followsKept ? lastKept : meantAfter);
    lastKept = BatchCaptureStore.pageId(photo);
    keptForRetry.add(photo);
    return true;
  }

  /** A page deleted on purpose takes its photo along, should it still wait for the journal. */
  public void pageRemoved(@NonNull String scanId) {
    unjournaled.removeIf(
        photo -> {
          boolean gone = BatchCaptureStore.pageId(photo).equals(scanId);
          if (gone) captures.done(photo);
          return gone;
        });
  }

  /**
   * Keeps the fallback corners for the pages still waiting, should the process die.
   *
   * @param corners the pipeline's current ones, or {@code null}
   */
  public void saveCorners(@Nullable double[][] corners) {
    if (corners == null || corners == savedCorners) return;
    captures.saveCorners(corners);
    savedCorners = corners;
  }

  /** The documents of an earlier run still to keep in the journal; written by {@link #sync}. */
  void setRecoveryFailed(@NonNull List<List<String>> documents) {
    recoveryFailed = new ArrayList<>(documents);
  }

  /**
   * Rewrites the recovery journal: the documents of an earlier run still to recover, then the
   * documents of this session not exported; records the open document and protects the pages of the
   * session from automatic cleanup. Once written, the photos that waited for it are deleted.
   */
  public void sync(
      @NonNull List<List<String>> unexported,
      @Nullable String openPageId,
      @NonNull List<String> sessionIds) {
    List<List<String>> all = new ArrayList<>(recoveryFailed);
    all.addAll(unexported);
    boolean saved = journal.save(all);
    journal.saveOpenPage(openPageId);
    BatchSessionPages.protect(sessionToken, sessionIds);
    if (saved) {
      unjournaled.forEach(captures::done);
      unjournaled.clear();
    }
  }

  /** The session is over: only the journal protects what could not be exported. */
  public void release() {
    BatchSessionPages.release(sessionToken);
  }
}
