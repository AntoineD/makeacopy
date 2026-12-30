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
import android.util.Log;
import androidx.annotation.NonNull;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.data.RegistryCleaner;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.ml.docquad.DocQuadRunner;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Processes the captures and exports the documents an earlier run left behind. Blocking; runs on
 * the processing (executor) thread, as the first task of a session. The recovered pages are not put
 * in the session's stack ("annule" cannot touch them); the failed documents stay in the journal for
 * the next start.
 */
public final class BatchRecovery {

  private static final String TAG = "BatchRecovery";

  /**
   * What {@link #run} did; all zero if there was nothing to do.
   *
   * @param recovered documents exported
   * @param failed documents not exported
   * @param missing pages that are gone
   * @param waiting captures left for a later start
   * @param unreadable the journal could not be read and was set aside
   */
  public record Outcome(int recovered, int failed, int missing, int waiting, boolean unreadable) {}

  private final Context app;
  private final DocQuadRunner docQuadRunner;
  private final ScansRepository scansRepository;
  private final BatchScanSettings settings;
  private final BatchCaptureStore captures;
  private final BatchSessionLedger ledger;
  private final BatchScanPipeline pipeline;

  /**
   * @param pipeline the session's, used for the exports
   */
  public BatchRecovery(
      @NonNull Context ctx,
      @NonNull DocQuadRunner docQuadRunner,
      @NonNull ScansRepository scansRepository,
      @NonNull BatchScanSettings settings,
      @NonNull BatchCaptureStore captures,
      @NonNull BatchSessionLedger ledger,
      @NonNull BatchScanPipeline pipeline) {
    this.app = ctx.getApplicationContext();
    this.docQuadRunner = docQuadRunner;
    this.scansRepository = scansRepository;
    this.settings = settings;
    this.captures = captures;
    this.ledger = ledger;
    this.pipeline = pipeline;
  }

  /**
   * @param syncJournal rewrites the journal through the ledger
   */
  @NonNull
  public Outcome run(@NonNull Runnable syncJournal) {
    List<List<String>> pending = ledger.journal().load();
    boolean unreadable = ledger.journal().takeUnreadable();
    CompletedScansRegistry registry = CompletedScansRegistry.get(app);
    int lost = 0;
    // An unreadable registry cannot take new pages: the captures wait for a later start
    BatchCaptureStore.Replay replay;
    if (registry.isReadable()) {
      replay = replayLeftovers(pending);
      pending = replay.documents();
      lost = replay.lost();
    } else {
      replay = captures.defer(pending, ledger.journal().loadOpenPage());
    }
    int waiting = replay.waiting();
    // Waiting captures have their own copy now; this session starts without a fallback
    captures.clearCorners();
    if (pending.isEmpty() && lost == 0 && waiting == 0) {
      return new Outcome(0, 0, 0, 0, unreadable);
    }
    // Registry unreadable or damaged: a page it does not list is unknown, not gone. Such documents
    // stay in the journal for a later start.
    final List<List<String>> unknown =
        registry.isTrustworthy()
            ? List.of()
            : BatchExportJournal.withUnknownPages(pending, id -> registry.findById(id) != null);
    // Documents a waiting capture belongs to are not exported before it had its chance
    List<List<String>> aside = new ArrayList<>(unknown);
    for (List<String> doc : replay.held()) {
      if (!aside.contains(doc)) aside.add(doc);
    }
    List<List<String>> todo = new ArrayList<>(pending);
    todo.removeAll(aside);
    // Keeps these in the journal
    Consumer<List<List<String>>> keep =
        stillPending -> {
          List<List<String>> kept = new ArrayList<>(aside);
          kept.addAll(stillPending);
          ledger.setRecoveryFailed(kept);
          syncJournal.run();
        };
    BatchExportJournal.Recovery r =
        BatchExportJournal.<BatchScanPipeline.Page>recover(
            todo,
            id -> {
              CompletedScan scan = registry.findById(id);
              // Without its image the page is gone too: it would make every export of the
              // document fail, at each start
              return scan == null || !hasImage(scan)
                  ? null
                  : BatchScanPipeline.Page.fromPersisted(scan);
            },
            pages -> {
              try {
                pipeline.exportDocument(pages);
                return true;
              } catch (Throwable t) {
                Log.w(TAG, "Recovery export failed", t);
                return false;
              }
            },
            // After each document: a kill mid-recovery must not export a document twice
            keep);
    keep.accept(r.remaining());
    // Documents held back because of unknown pages are not exported either
    return new Outcome(
        r.recovered(),
        r.remaining().size() + unknown.size(),
        r.missing() + lost,
        waiting,
        unreadable);
  }

  /**
   * Processes the captures an earlier process did not get to, and adds them to the journal's
   * documents (registry readable).
   */
  private BatchCaptureStore.Replay replayLeftovers(List<List<String>> pending) {
    BatchExportJournal journal = ledger.journal();
    // Its own pipeline: the corners of old pages must not become this session's fallback
    BatchScanPipeline replayer =
        new BatchScanPipeline(app, docQuadRunner, scansRepository, settings);
    try {
      return captures.replay(
          pending,
          journal.loadOpenPage(),
          (entry, fallback) -> {
            replayer.seedCorners(fallback);
            try {
              BatchScanPipeline.Page page = replayer.processPage(entry.photo(), entry.crop());
              page.releaseBitmap();
              return new BatchCaptureStore.Result(page.scanId(), false, replayer.lastCorners());
            } catch (BatchScanPipeline.PipelineException e) {
              Log.w(TAG, "Leftover capture failed", e);
              return new BatchCaptureStore.Result(
                  null, e.reason.isDefinitive(), replayer.lastCorners());
            }
          },
          id -> RegistryCleaner.removeEntryAndFiles(app, id),
          (documents, openPage) -> {
            if (!journal.save(documents)) return false;
            journal.saveOpenPage(openPage);
            return true;
          });
    } finally {
      replayer.close();
    }
  }

  private static boolean hasImage(CompletedScan scan) {
    return scan.filePath() != null && new File(scan.filePath()).isFile();
  }
}
