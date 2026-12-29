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

import static org.junit.Assert.assertArrayEquals;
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
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BatchCaptureStoreTest {

  private static final CropSpec AUTO = new CropSpec(CropMode.AUTO, null);

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private BatchCaptureStore store;
  private final List<String> deleted = new ArrayList<>();
  private List<List<String>> saved;
  private String savedOpen;

  @Before
  public void setUp() {
    store = new BatchCaptureStore(new File(tmp.getRoot(), "captures"));
  }

  /** A capture queued by a process that died. */
  private File leftover(Request request, String pageId) throws IOException {
    File f = store.create();
    Files.write(f.toPath(), pageId.getBytes(StandardCharsets.UTF_8));
    store.queued(f, request, AUTO);
    BatchCaptureStore.forgetLive(f);
    return f;
  }

  /** Replays with the page id taken from the photo; "bad" fails. */
  private BatchCaptureStore.Replay replay(List<List<String>> docs, String openId) {
    return store.replay(
        docs,
        openId,
        e -> {
          try {
            String id = new String(Files.readAllBytes(e.photo().toPath()), StandardCharsets.UTF_8);
            return id.equals("bad") ? null : id;
          } catch (IOException ex) {
            return null;
          }
        },
        deleted::add,
        (d, open) -> {
          saved = d;
          savedOpen = open;
        });
  }

  @Test
  public void liveCapturesAreNotLeftOver() throws IOException {
    File f = store.create();
    store.queued(f, Request.SCAN, AUTO);
    assertTrue(store.leftovers().isEmpty());
    assertTrue(f.isFile());
    store.done(f);
    assertFalse(f.exists());
    assertEquals(0, f.getParentFile().list().length);
  }

  @Test
  public void leftoversKeepOrderRequestAndCrop() throws IOException {
    double[][] corners = {{0.1, 0.2}, {0.9, 0.2}, {0.9, 0.8}, {0.1, 0.8}};
    File first = store.create();
    File second = store.create();
    store.queued(first, Request.SUITE, new CropSpec(CropMode.FIXED, corners));
    store.queued(second, Request.REFAIS, AUTO);
    BatchCaptureStore.forgetLive(second);
    BatchCaptureStore.forgetLive(first);

    List<BatchCaptureStore.Entry> entries = store.leftovers();

    assertEquals(2, entries.size());
    assertEquals(first, entries.get(0).photo());
    assertEquals(Request.SUITE, entries.get(0).request());
    assertEquals(CropMode.FIXED, entries.get(0).crop().mode());
    assertArrayEquals(corners[2], entries.get(0).crop().fixedCorners()[2], 0);
    assertNull(entries.get(1).crop().fixedCorners());
    assertEquals(0, entries.get(1).attempts());
    store.markAttempt(entries.get(1));
    assertEquals(1, store.leftovers().get(1).attempts());
  }

  @Test
  public void incompleteCapturesAreDeleted() throws IOException {
    File photoOnly = store.create();
    BatchCaptureStore.forgetLive(photoOnly);
    File sidecarOnly = leftover(Request.SCAN, "a");
    assertTrue(sidecarOnly.delete());
    assertTrue(store.leftovers().isEmpty());
    assertEquals(0, photoOnly.getParentFile().list().length);
  }

  @Test
  public void replayAppendsToTheOpenDocumentOnly() throws IOException {
    leftover(Request.SUITE, "c");
    BatchCaptureStore.Replay r = replay(List.of(List.of("x"), List.of("a", "b")), "b");
    assertEquals(List.of(List.of("x"), List.of("a", "b", "c")), r.documents());
    assertEquals(r.documents(), saved);
    assertEquals("c", savedOpen);
    assertEquals(0, r.lost());
    assertTrue(store.leftovers().isEmpty());
  }

  @Test
  public void replayDoesNotAppendToAClosedDocument() throws IOException {
    leftover(Request.SUITE, "c");
    leftover(Request.SUITE, "d");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "gone");
    assertEquals(List.of(List.of("a"), List.of("c", "d")), r.documents());
  }

  @Test
  public void replayRetakeReplacesAReplayedPage() throws IOException {
    leftover(Request.SUITE, "b");
    leftover(Request.REFAIS, "b2");
    assertEquals(List.of(List.of("a", "b2")), replay(List.of(List.of("a")), "a").documents());
    assertEquals(List.of("b"), deleted);
  }

  /** "suite" failed, then "refais" was waiting: the last saved page is not the one to replace. */
  @Test
  public void replayRetakeNeverDeletesAPageSavedBefore() throws IOException {
    leftover(Request.REFAIS, "b");
    assertEquals(List.of(List.of("a", "b")), replay(List.of(List.of("a")), "a").documents());
    assertTrue(deleted.isEmpty());
  }

  @Test
  public void replayRetakeAfterAFailedOneStillKeepsTheSavedPage() throws IOException {
    leftover(Request.REFAIS, "bad");
    leftover(Request.REFAIS, "b");
    assertEquals(List.of(List.of("a", "b")), replay(List.of(List.of("a")), "a").documents());
    assertTrue(deleted.isEmpty());
  }

  @Test
  public void failedScanEndsTheOpenDocumentInReplayToo() throws IOException {
    leftover(Request.SCAN, "bad");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "a");
    assertEquals(1, r.lost());
    assertNull(savedOpen);
    leftover(Request.SCAN, "bad");
    leftover(Request.SUITE, "b");
    r = replay(List.of(List.of("a")), "a");
    assertEquals(List.of(List.of("a"), List.of("b")), r.documents());
  }

  @Test
  public void captureThatNeverFinishesIsGivenUp() throws IOException {
    File f = leftover(Request.SCAN, "a");
    store.markAttempt(store.leftovers().get(0));
    store.markAttempt(store.leftovers().get(0));
    BatchCaptureStore.Replay r = replay(List.of(), null);
    assertEquals(1, r.lost());
    assertTrue(r.documents().isEmpty());
    assertFalse(f.exists());
  }

  @Test
  public void unreadableSidecarCountsAsLost() throws IOException {
    File f = leftover(Request.SCAN, "a");
    Files.write(new File(f.getPath() + ".json").toPath(), new byte[0]);
    assertEquals(1, replay(List.of(), null).lost());
    assertFalse(f.exists());
  }

  @Test
  public void replayWithoutLeftoversChangesNothing() {
    assertEquals(List.of(List.of("a")), replay(List.of(List.of("a")), "a").documents());
    assertNull(saved);
  }
}
