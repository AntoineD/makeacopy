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
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
  public void corruptedOrMissingContentIsEmpty() {
    assertTrue(BatchExportJournal.parse(null).isEmpty());
    assertTrue(BatchExportJournal.parse("").isEmpty());
    assertTrue(BatchExportJournal.parse("{not json").isEmpty());
    assertTrue(BatchExportJournal.parse("{\"a\":1}").isEmpty());
    assertTrue(BatchExportJournal.parse("null").isEmpty());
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
  public void corruptedFileLoadsEmpty() throws IOException {
    File f = tmp.newFile("pending.json");
    Files.write(f.toPath(), "[[\"a\"".getBytes(StandardCharsets.UTF_8));
    assertTrue(new BatchExportJournal(f).load().isEmpty());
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
    assertEquals(2, r.failed());
    assertEquals(List.of(List.of("c", "d"), List.of("d")), r.remaining());
    // after each document of the journal: failures so far + documents not processed yet
    assertEquals(4, progress.size());
    assertEquals(List.of(List.of("gone2"), List.of("c", "d"), List.of("d")), progress.get(0));
    assertEquals(List.of(List.of("c", "d"), List.of("d")), progress.get(1));
    assertEquals(List.of(List.of("c", "d"), List.of("d")), progress.get(2));
    assertEquals(List.of(List.of("c", "d"), List.of("d")), progress.get(3));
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
    assertEquals(1, r.failed());
    assertEquals(List.of(List.of("a")), r.remaining());
  }
}
