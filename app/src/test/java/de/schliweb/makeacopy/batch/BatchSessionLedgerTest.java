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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import de.schliweb.makeacopy.batch.BatchDocumentStack.Request;
import de.schliweb.makeacopy.batch.BatchScanSettings.CropMode;
import de.schliweb.makeacopy.batch.BatchScanSettings.CropSpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BatchSessionLedgerTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private BatchCaptureStore captures;
  private BatchExportJournal journal;
  private BatchSessionLedger ledger;
  private File journalDir;

  @Before
  public void setUp() {
    captures = new BatchCaptureStore(new File(tmp.getRoot(), "captures"));
    journalDir = new File(tmp.getRoot(), "journal");
    journal = new BatchExportJournal(new File(journalDir, "pending.json"));
    ledger = new BatchSessionLedger(journal, captures);
  }

  /** The protected pages are static: other tests must not see them. */
  @After
  public void tearDown() {
    ledger.release();
  }

  private File photo() throws IOException {
    File f = captures.create(Request.SCAN, new CropSpec(CropMode.AUTO, null));
    Files.write(f.toPath(), "photo".getBytes(StandardCharsets.UTF_8));
    return f;
  }

  private static String id(File photo) {
    return BatchCaptureStore.pageId(photo);
  }

  private void sync(File... pages) {
    List<String> ids = java.util.Arrays.stream(pages).map(BatchSessionLedgerTest::id).toList();
    ledger.sync(ids.isEmpty() ? List.of() : List.of(ids), null, ids);
  }

  @Test
  public void photoGoesOnlyOnceTheJournalHasItsPage() throws IOException {
    File photo = photo();

    ledger.requestStarted(Request.SCAN);
    ledger.pageSaved(photo);

    assertTrue(photo.exists());
    sync(photo);
    assertFalse(photo.exists());
    assertEquals(List.of(List.of(id(photo))), journal.load());
  }

  @Test
  public void failedJournalWriteKeepsThePhotoUntilOneSucceeds() throws IOException {
    assertTrue(journalDir.createNewFile()); // a file where the journal's directory goes
    File photo = photo();
    ledger.requestStarted(Request.SCAN);
    ledger.pageSaved(photo);

    sync(photo);
    assertTrue(photo.exists());

    assertTrue(journalDir.delete());
    sync(photo);
    assertFalse(photo.exists());
  }

  @Test
  public void passingFailureKeepsAndFinalFailureDeletes() throws IOException {
    File passing = photo();
    File definitive = photo();

    ledger.requestStarted(Request.SCAN);
    assertTrue(ledger.pageFailed(passing, false, null));
    ledger.requestStarted(Request.SCAN);
    assertFalse(ledger.pageFailed(definitive, true, null));

    assertTrue(passing.exists());
    assertFalse(definitive.exists());
    assertEquals(passing, captures.leftovers().get(0).photo()); // for the next start
  }

  @Test
  public void retakeDeletesTheKeptPhoto() throws IOException {
    File kept = photo();
    ledger.requestStarted(Request.SCAN);
    ledger.pageFailed(kept, false, null);

    ledger.requestStarted(Request.REFAIS);
    ledger.retakeSaved();

    assertFalse(kept.exists());
  }

  @Test
  public void anotherRequestKeepsTheKeptPhotoForGood() throws IOException {
    for (Request other : new Request[] {Request.SCAN, Request.SUITE}) {
      File kept = photo();
      ledger.requestStarted(Request.SCAN);
      ledger.pageFailed(kept, false, null);

      ledger.requestStarted(other);
      ledger.requestStarted(Request.REFAIS);
      ledger.retakeSaved();

      assertTrue(other.name(), kept.exists());
    }
  }

  @Test
  public void undoKeepsTheKeptPhotoForGood() throws IOException {
    File kept = photo();
    ledger.requestStarted(Request.SCAN);
    ledger.pageFailed(kept, false, null);

    ledger.forgetKept();
    ledger.requestStarted(Request.REFAIS);
    ledger.retakeSaved();

    assertTrue(kept.exists());
  }

  private String keptFollows(Request request, String meantAfter) throws IOException {
    File f = photo();
    ledger.requestStarted(request);
    ledger.pageFailed(f, false, meantAfter);
    return captures.leftovers().stream()
        .filter(e -> e.photo().equals(f))
        .findFirst()
        .get()
        .follows();
  }

  @Test
  public void keptPhotoRecordsThePageItWasMeantToFollow() throws IOException {
    assertEquals("p", keptFollows(Request.SUITE, "p"));
    ledger.requestStarted(Request.SUITE); // an attempt that took no photo
    assertEquals("p", keptFollows(Request.REFAIS, "p"));
    ledger.requestStarted(Request.SUITE);
    assertNull(keptFollows(Request.SCAN, null));
  }

  @Test
  public void keptPhotoFollowsTheOneKeptJustBefore() throws IOException {
    File scan = photo();
    ledger.requestStarted(Request.SCAN);
    ledger.pageFailed(scan, false, null);
    assertEquals(id(scan), keptFollows(Request.SUITE, null));
    File kept = photo();
    ledger.requestStarted(Request.SUITE);
    ledger.pageFailed(kept, false, "p");
    assertEquals(id(kept), keptFollows(Request.REFAIS, "p"));
  }

  @Test
  public void anythingBetweenForgetsTheKeptPhoto() throws IOException {
    Runnable[] between = {
      () -> ledger.requestStarted(Request.SUITE),
      ledger::forgetKept,
      () -> {
        try {
          ledger.requestStarted(Request.SUITE);
          ledger.pageSaved(photo());
          ledger.requestStarted(Request.SUITE);
          ledger.pageFailed(photo(), true, "p");
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }
    };
    for (Runnable event : between) {
      ledger.requestStarted(Request.SUITE);
      ledger.pageFailed(photo(), false, "p");
      event.run();
      assertEquals("q", keptFollows(Request.SUITE, "q"));
    }
  }

  @Test
  public void removedPageTakesItsWaitingPhotoAlong() throws IOException {
    File removed = photo();
    File other = photo();
    ledger.requestStarted(Request.SCAN);
    ledger.pageSaved(removed);
    ledger.requestStarted(Request.SUITE);
    ledger.pageSaved(other);

    ledger.pageRemoved(id(removed));

    assertFalse(removed.exists());
    assertTrue(other.exists());
  }

  @Test
  public void releaseEndsTheProtectionOfTheSessionPages() throws IOException {
    File photo = photo();
    sync(photo);
    assertTrue(BatchSessionPages.all().contains(id(photo)));

    ledger.release();

    assertFalse(BatchSessionPages.all().contains(id(photo)));
  }
}
