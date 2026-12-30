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

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BatchExportJournalTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static List<List<String>> docs() {
    return List.of(List.of("a", "b"), List.of("c"));
  }

  @Test
  public void serializationRoundTrip() {
    assertEquals(docs(), BatchExportJournal.parse(BatchExportJournal.serialize(docs())));
  }

  @Test
  public void corruptedOrMissingContentIsNoJournal() {
    assertNull(BatchExportJournal.parse(null));
    assertNull(BatchExportJournal.parse(""));
    assertNull(BatchExportJournal.parse("{not json"));
    assertNull(BatchExportJournal.parse("{\"a\":1}"));
    assertNull(BatchExportJournal.parse("null"));
  }

  @Test
  public void sanitizeDropsBlankIdsAndEmptyDocuments() {
    List<String> withNull = new ArrayList<>();
    withNull.add(null);
    withNull.add(" ");
    withNull.add("x");
    List<List<String>> in = new ArrayList<>();
    in.add(withNull);
    in.add(new ArrayList<>());
    in.add(null);
    assertEquals(List.of(List.of("x")), BatchExportJournal.sanitize(in));
  }

  @Test
  public void saveTellsWhetherTheContentIsOnDisk() throws IOException {
    BatchExportJournal ok = new BatchExportJournal(new File(tmp.getRoot(), "ok/pending.json"));
    assertTrue(ok.save(docs()));
    assertTrue(ok.save(List.of()));
    File blocked = tmp.newFile("blocked"); // a file where the directory should be
    assertFalse(new BatchExportJournal(new File(blocked, "pending.json")).save(docs()));
  }

  @Test
  public void fileRoundTripAndEmptyRemovesFile() throws IOException {
    File f = new File(tmp.getRoot(), "sub/pending.json");
    BatchExportJournal j = new BatchExportJournal(f);
    assertTrue(j.load().isEmpty());
    j.save(docs());
    assertTrue(f.isFile());
    assertEquals(docs(), j.load());
    j.save(List.of(List.of("z")));
    assertEquals(List.of(List.of("z")), j.load());
    j.save(List.of());
    assertFalse(f.exists());
    assertTrue(j.load().isEmpty());
  }

  @Test
  public void pageIdsListsThePagesOfAllDocuments() throws IOException {
    BatchExportJournal j = new BatchExportJournal(new File(tmp.getRoot(), "pending.json"));
    assertTrue(j.pageIds().isEmpty());
    j.save(docs());
    assertEquals(Set.of("a", "b", "c"), j.pageIds());
  }

  /** Deleting first would lose the pending documents if the process died before the rename. */
  @Test
  public void replacingNeverDeletesTheOldJournal() {
    int[] deletions = {0};
    File f =
        new File(tmp.getRoot(), "pending.json") {
          @Override
          public boolean delete() {
            deletions[0]++;
            return super.delete();
          }
        };
    BatchExportJournal j = new BatchExportJournal(f);
    j.save(docs());
    j.save(List.of(List.of("z")));
    assertEquals(0, deletions[0]);
    assertEquals(List.of(List.of("z")), j.load());
    assertFalse(new File(tmp.getRoot(), "pending.json.tmp").exists());
  }

  @Test
  public void corruptedFileLoadsEmpty() throws IOException {
    File f = tmp.newFile("pending.json");
    Files.write(f.toPath(), "[[\"a\"".getBytes(StandardCharsets.UTF_8));
    assertTrue(new BatchExportJournal(f).load().isEmpty());
  }

  @Test
  public void forFilesDirUsesBatchSubfolder() {
    File filesDir = tmp.getRoot();
    BatchExportJournal.forFilesDir(filesDir).save(docs());
    File expected = new File(filesDir, "batch/pending_documents.json");
    assertTrue(expected.isFile());
    assertEquals(docs(), new BatchExportJournal(expected).load());
  }

  @Test
  public void unreadableFileLoadsEmpty() throws IOException {
    File f = tmp.newFile("pending.json");
    BatchExportJournal j = new BatchExportJournal(f);
    j.save(docs());
    assertTrue(f.setReadable(false));
    try {
      assumeFalse(f.canRead()); // root reads anything
      assertTrue(j.load().isEmpty());
    } finally {
      f.setReadable(true);
    }
  }

  /**
   * A journal and its ".tmp" in a directory made read-only: both can be rewritten, but neither
   * delete nor rename works. Runs {@code body} and restores the permissions.
   */
  private void withReadOnlyDir(Consumer<BatchExportJournal> body) throws IOException {
    File dir = tmp.newFolder("ro");
    File f = new File(dir, "pending.json");
    BatchExportJournal j = new BatchExportJournal(f);
    j.save(List.of(List.of("old-and-much-longer-than-the-new-content")));
    Files.write(new File(dir, "pending.json.tmp").toPath(), new byte[0]);
    assertTrue(dir.setWritable(false));
    try {
      assumeFalse(dir.canWrite()); // root writes anything
      body.accept(j);
      assertTrue(f.isFile());
    } finally {
      dir.setWritable(true);
    }
  }

  @Test
  public void saveFallsBackToCopyWhenDeleteAndRenameFail() throws IOException {
    withReadOnlyDir(
        j -> {
          j.save(docs());
          assertEquals(docs(), j.load());
        });
  }

  @Test
  public void savingEmptyWhenFileCannotBeDeletedLoadsEmpty() throws IOException {
    withReadOnlyDir(
        j -> {
          j.save(List.of());
          assertTrue(j.load().isEmpty());
        });
  }

  @Test
  public void saveNeverThrowsWhenTargetCannotBeWritten() throws IOException {
    File target = tmp.newFolder("pending.json");
    File child = new File(target, "child");
    assertTrue(child.createNewFile());
    BatchExportJournal j = new BatchExportJournal(target);
    j.save(docs());
    j.save(List.of());
    assertTrue(child.isFile());
    assertTrue(j.load().isEmpty());
  }

  @Test
  public void recoverExportsKnownPagesAndKeepsFailures() {
    Set<String> present = Set.of("a", "c", "d");
    List<List<String>> journal =
        List.of(List.of("a", "gone"), List.of("gone2"), List.of("c", "d"), List.of("d"));
    List<List<String>> exported = new ArrayList<>();
    List<List<List<String>>> progress = new ArrayList<>();
    BatchExportJournal.Recovery r =
        BatchExportJournal.recover(
            journal,
            id -> present.contains(id) ? id : null,
            pages -> {
              exported.add(pages);
              return !pages.contains("d");
            },
            progress::add);
    assertEquals(List.of(List.of("a"), List.of("c", "d"), List.of("d")), exported);
    assertEquals(1, r.recovered());
    assertEquals(2, r.remaining().size());
    assertEquals(List.of(List.of("c", "d"), List.of("d")), r.remaining());
    // after each document of the journal: failures so far + documents not processed yet
    assertEquals(4, progress.size());
    assertEquals(List.of(List.of("gone2"), List.of("c", "d"), List.of("d")), progress.get(0));
    assertEquals(List.of(List.of("c", "d"), List.of("d")), progress.get(1));
    assertEquals(List.of(List.of("c", "d"), List.of("d")), progress.get(2));
    assertEquals(List.of(List.of("c", "d"), List.of("d")), progress.get(3));
  }

  @Test
  public void withUnknownPagesSelectsDocumentsMissingAtLeastOnePage() {
    Set<String> known = Set.of("a", "b", "c");
    assertEquals(
        List.of(List.of("a", "x"), List.of("y")),
        BatchExportJournal.withUnknownPages(
            List.of(List.of("a", "b"), List.of("a", "x"), List.of("y"), List.of("c")),
            known::contains));
  }

  @Test
  public void recoverTreatsExceptionAsFailure() {
    BatchExportJournal.Recovery r =
        BatchExportJournal.recover(
            List.of(List.of("a")),
            id -> id,
            pages -> {
              throw new IllegalStateException("boom");
            },
            p -> {});
    assertEquals(0, r.recovered());
    assertEquals(1, r.remaining().size());
    assertEquals(List.of(List.of("a")), r.remaining());
  }

  @Test
  public void openPageRoundTripAndNullRemovesIt() {
    File f = new File(tmp.getRoot(), "sub/pending.json");
    BatchExportJournal j = new BatchExportJournal(f);
    assertNull(j.loadOpenPage());
    j.saveOpenPage("abc");
    assertEquals("abc", new BatchExportJournal(f).loadOpenPage());
    assertTrue(new File(f.getParentFile(), "open_page.txt").isFile());
    j.saveOpenPage(null);
    assertNull(j.loadOpenPage());
    assertFalse(new File(f.getParentFile(), "open_page.txt").exists());
  }

  @Test
  public void recoverCountsMissingPagesAlsoOfDroppedDocuments() {
    BatchExportJournal.Recovery r =
        BatchExportJournal.<String>recover(
            List.of(List.of("a", "gone1"), List.of("gone2", "gone3")),
            id -> id.startsWith("gone") ? null : id,
            pages -> true,
            pending -> {});
    assertEquals(1, r.recovered());
    assertEquals(3, r.missing());
  }

  private File damaged() throws IOException {
    File f = new File(tmp.getRoot(), "pending.json");
    Files.write(f.toPath(), "[[\"a\"".getBytes(StandardCharsets.UTF_8));
    return f;
  }

  @Test
  public void damagedFileIsSetAsideReportedAndNotOverwritten() throws IOException {
    File f = damaged();
    BatchExportJournal j = new BatchExportJournal(f);
    assertTrue(j.load().isEmpty());
    assertTrue(j.takeUnreadable());
    assertFalse(j.takeUnreadable());
    File aside = new File(f.getPath() + ".unreadable");
    j.save(List.of(List.of("b")));
    j.save(List.of());
    assertEquals("[[\"a\"", new String(Files.readAllBytes(aside.toPath()), StandardCharsets.UTF_8));
    assertThrows(IOException.class, j::pageIds);

    damaged(); // a second one does not take its place
    j.load();
    assertTrue(new File(f.getPath() + ".unreadable2").isFile());
    assertTrue(aside.isFile());
  }

  @Test
  public void setAsideFileReadableAgainIsMergedBeforeTheNewerDocuments() throws IOException {
    File f = new File(tmp.getRoot(), "pending.json");
    BatchExportJournal j = new BatchExportJournal(f);
    j.save(List.of(List.of("new")));
    File aside = new File(f.getPath() + ".unreadable");
    Files.write(aside.toPath(), "[[\"old\"]]".getBytes(StandardCharsets.UTF_8));
    assertEquals(Set.of("old", "new"), j.pageIds());
    assertTrue("pageIds changes nothing", aside.isFile());

    assertEquals(List.of(List.of("old"), List.of("new")), j.load());
    assertFalse(aside.exists());
    assertFalse(j.takeUnreadable());
    assertEquals(Set.of("old", "new"), j.pageIds());
    assertEquals(List.of(List.of("old"), List.of("new")), new BatchExportJournal(f).load());
  }

  @Test
  public void pageIdsDoesNotSetAside() throws IOException {
    File f = damaged();
    BatchExportJournal j = new BatchExportJournal(f);
    assertThrows(IOException.class, j::pageIds);
    assertTrue(f.isFile());
  }
}
