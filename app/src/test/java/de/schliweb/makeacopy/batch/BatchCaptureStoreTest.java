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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;

import de.schliweb.makeacopy.batch.BatchDocumentStack.Request;
import de.schliweb.makeacopy.batch.BatchScanSettings.Aspect;
import de.schliweb.makeacopy.batch.BatchScanSettings.CropMode;
import de.schliweb.makeacopy.batch.BatchScanSettings.CropSpec;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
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
  private final List<String> processed = new ArrayList<>();
  private final List<double[][]> seeds = new ArrayList<>();
  private boolean saveFails;

  @Before
  public void setUp() {
    store = new BatchCaptureStore(new File(tmp.getRoot(), "captures"));
  }

  /** A capture queued by a process that died. */
  private File leftover(Request request, String pageId) throws IOException {
    File f = shot(request, AUTO, pageId);
    BatchCaptureStore.forgetLive(f);
    return f;
  }

  /** A live capture with its picture. */
  private File shot(Request request, CropSpec crop, String content) throws IOException {
    File f = store.create(request, crop);
    Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    return f;
  }

  /**
   * Replays with the page id taken from the photo. "bad" fails for good, "busy" for now, "boom"
   * throws; "seen:x" detects corners filled with x and gives the page x.
   */
  private BatchCaptureStore.Replay replay(List<List<String>> docs, String openId) {
    return store.replay(
        docs,
        openId,
        (e, fallback) -> {
          try {
            String id = new String(Files.readAllBytes(e.photo().toPath()), StandardCharsets.UTF_8);
            processed.add(id);
            seeds.add(fallback);
            if (id.equals("boom")) throw new IllegalStateException(id);
            if (id.equals("bad")) return new BatchCaptureStore.Result(null, true, fallback);
            if (id.equals("busy")) return new BatchCaptureStore.Result(null, false, fallback);
            if (id.startsWith("seen:")) {
              id = id.substring("seen:".length());
              return new BatchCaptureStore.Result(id, false, corners(Double.parseDouble(id)));
            }
            return new BatchCaptureStore.Result(id, false, fallback);
          } catch (IOException ex) {
            throw new UncheckedIOException(ex);
          }
        },
        deleted::add,
        (d, open) -> {
          if (saveFails) return false;
          saved = d;
          savedOpen = open;
          return true;
        });
  }

  private static double[][] corners(double v) {
    return new double[][] {{v, v}, {v, v}, {v, v}, {v, v}};
  }

  private File setAside(File photo) {
    return new File(new File(photo.getParentFile(), "set_aside"), photo.getName());
  }

  @Test
  public void liveCapturesAreNotLeftOver() throws IOException {
    File f = shot(Request.SCAN, AUTO, "a");
    assertTrue(store.leftovers().isEmpty());
    assertTrue(f.isFile());
    store.done(f);
    assertFalse(f.exists());
    assertEquals(0, f.getParentFile().list().length);
  }

  @Test
  public void leftoversKeepOrderRequestAndCrop() throws IOException {
    double[][] corners = {{0.1, 0.2}, {0.9, 0.2}, {0.9, 0.8}, {0.1, 0.8}};
    File first = shot(Request.SUITE, new CropSpec(CropMode.FIXED, corners), "a");
    File second = shot(Request.REFAIS, AUTO, "b");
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
  public void createWritesTheSidecarBeforeThePhotoIsTaken() throws IOException {
    File f = store.create(Request.SCAN, AUTO);
    assertEquals(0, f.length());
    assertTrue(new File(f.getPath() + ".json").isFile());
  }

  @Test
  public void failedSidecarWriteThrowsAndLeavesNothing() throws IOException {
    File dir = new File(tmp.getRoot(), "captures");
    assertTrue(dir.mkdir());
    assertTrue(dir.setWritable(false));
    try {
      assumeFalse(dir.canWrite()); // root writes anything
      assertThrows(IOException.class, () -> store.create(Request.SCAN, AUTO));
      assertEquals(0, dir.list().length);
    } finally {
      dir.setWritable(true);
    }
  }

  @Test
  public void emptyPhotosAndLoneSidecarsAreDeleted() throws IOException {
    File empty = store.create(Request.SCAN, AUTO);
    BatchCaptureStore.forgetLive(empty);
    File sidecarOnly = leftover(Request.SCAN, "a");
    assertTrue(sidecarOnly.delete());
    assertTrue(store.leftovers().isEmpty());
    assertEquals(0, empty.getParentFile().list().length);
  }

  @Test
  public void photoWithoutSidecarIsSetAside() throws IOException {
    File f = leftover(Request.SCAN, "a");
    assertTrue(new File(f.getPath() + ".json").delete());
    assertTrue(store.leftovers().isEmpty());
    assertFalse(f.exists());
    assertTrue(setAside(f).isFile());
  }

  @Test
  public void captureKeptForRetryIsLeftOverInTheSameProcess() throws IOException {
    File f = shot(Request.SUITE, AUTO, "a");
    store.keepForRetry(f);
    assertEquals(f, new BatchCaptureStore(f.getParentFile()).leftovers().get(0).photo());
  }

  @Test
  public void failedSaveStopsTheReplayAndKeepsEverything() throws IOException {
    File first = leftover(Request.REFAIS, "b");
    leftover(Request.SUITE, "c");
    saveFails = true;
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "a");
    assertEquals(List.of(List.of("a")), r.documents());
    assertEquals(0, r.lost());
    assertEquals(2, r.waiting());
    assertEquals(List.of("b"), processed);
    assertEquals(first, store.leftovers().get(0).photo());
    assertEquals(2, store.leftovers().size());
  }

  @Test
  public void failedSaveDeletesNoReplacedPageAndCountsNoLoss() throws IOException {
    leftover(Request.SUITE, "b");
    leftover(Request.REFAIS, "b2");
    int[] saves = {0};
    BatchCaptureStore.Replay r =
        store.replay(
            List.of(),
            null,
            (e, fallback) ->
                new BatchCaptureStore.Result(
                    e.request() == Request.SUITE ? "b" : "b2", false, fallback),
            deleted::add,
            (d, open) -> saves[0]++ == 0);
    assertEquals(List.of(List.of("b")), r.documents());
    assertEquals(1, r.waiting());
    assertTrue(deleted.isEmpty());

    File bad = leftover(Request.SCAN, "bad");
    saveFails = true;
    r = replay(List.of(), null);
    assertEquals(0, r.lost());
    assertTrue(bad.isFile());
  }

  @Test
  public void aspectRatioRoundTripsAndIsAbsentFromOldSidecars() throws IOException {
    Aspect[] aspects = {new Aspect(false, 0.5), new Aspect(true, null), new Aspect(false, null)};
    for (Aspect a : aspects) {
      BatchCaptureStore.forgetLive(shot(Request.SCAN, new CropSpec(CropMode.AUTO, null, a), "a"));
    }
    File old = leftover(Request.SCAN, "a");
    Files.write(
        new File(old.getPath() + ".json").toPath(),
        "{\"request\":\"SCAN\",\"mode\":\"AUTO\",\"attempts\":0}"
            .getBytes(StandardCharsets.UTF_8));
    List<BatchCaptureStore.Entry> entries = store.leftovers();
    for (int i = 0; i < aspects.length; i++) {
      assertEquals(aspects[i], entries.get(i).crop().aspect());
    }
    assertNull(entries.get(aspects.length).crop().aspect());
    assertEquals(Request.SCAN, entries.get(aspects.length).request());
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
  public void captureThatNeverFinishesIsSetAsideAtTheLimit() throws IOException {
    File f = leftover(Request.SCAN, "a");
    for (int i = 0; i < 5; i++) store.markAttempt(store.leftovers().get(0));
    BatchCaptureStore.Replay r = replay(List.of(), null);
    assertEquals(1, r.lost());
    assertTrue(r.documents().isEmpty());
    assertTrue(processed.isEmpty());
    assertFalse(f.exists());
    assertTrue(setAside(f).isFile());
    assertTrue(new File(setAside(f).getPath() + ".json").isFile());
    assertTrue(store.leftovers().isEmpty());
    assertTrue(setAside(f).isFile());
  }

  @Test
  public void temporaryFailureStopsTheReplayAndKeepsTheOrder() throws IOException {
    leftover(Request.SUITE, "b");
    File busy = leftover(Request.SUITE, "busy");
    File later = leftover(Request.SUITE, "c");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "a");
    assertEquals(List.of(List.of("a", "b")), r.documents());
    assertEquals(0, r.lost());
    assertEquals(2, r.waiting());
    assertEquals(List.of("b", "busy"), processed);
    List<BatchCaptureStore.Entry> left = store.leftovers();
    assertEquals(busy, left.get(0).photo());
    assertEquals(later, left.get(1).photo());
    assertEquals(1, left.get(0).attempts());
    assertEquals(0, left.get(1).attempts());
  }

  @Test
  public void stoppingAtOnceKeepsTheOpenDocument() throws IOException {
    leftover(Request.SUITE, "boom");
    BatchCaptureStore.Replay r = replay(List.of(List.of("x"), List.of("a")), "a");
    assertEquals(List.of(List.of("x"), List.of("a")), r.documents());
    assertEquals(1, r.waiting());
    assertNull(saved);
  }

  @Test
  public void repeatedTemporaryFailureIsSetAsideAndTheReplayGoesOn() throws IOException {
    File f = leftover(Request.SUITE, "busy");
    leftover(Request.SUITE, "b");
    for (int i = 0; i < 4; i++) assertEquals(2, replay(List.of(), null).waiting());
    BatchCaptureStore.Replay r = replay(List.of(), null);
    assertEquals(1, r.lost());
    assertEquals(0, r.waiting());
    assertEquals(List.of(List.of("b")), r.documents());
    assertTrue(setAside(f).isFile());
    assertTrue(store.leftovers().isEmpty());
  }

  @Test
  public void committedCaptureIsNotDuplicated() throws IOException {
    File f = leftover(Request.SCAN, "a");
    String id = BatchCaptureStore.pageId(f);
    BatchCaptureStore.Replay r = replay(List.of(List.of(id)), id);
    assertEquals(List.of(List.of(id)), r.documents());
    assertEquals(0, r.lost());
    assertTrue(processed.isEmpty());
    assertFalse(f.exists());
  }

  @Test
  public void committedCaptureBehindAWaitingOneIsDeletedToo() throws IOException {
    leftover(Request.SUITE, "busy");
    File committed = leftover(Request.SCAN, "a");
    String id = BatchCaptureStore.pageId(committed);
    assertEquals(1, replay(List.of(List.of(id)), id).waiting());
    assertFalse(committed.exists());
  }

  @Test
  public void deferKeepsTheCapturesWithoutCountingAnAttempt() throws IOException {
    leftover(Request.SCAN, "a");
    File committed = leftover(Request.SCAN, "b");
    store.saveCorners(corners(1));
    assertEquals(1, store.defer(List.of(List.of(BatchCaptureStore.pageId(committed)))));
    assertFalse(committed.exists());
    assertEquals(0, store.leftovers().get(0).attempts());
    assertArrayEquals(corners(1), store.leftovers().get(0).fallback());
  }

  @Test
  public void cornersFileRoundTrip() throws IOException {
    assertNull(store.loadCorners());
    store.saveCorners(corners(0.25));
    assertArrayEquals(corners(0.25), store.loadCorners());
    leftover(Request.SCAN, "a");
    assertEquals(1, store.leftovers().size());
    store.clearCorners();
    assertNull(store.loadCorners());
  }

  @Test
  public void replayStartsWithTheSavedCornersAndUpdatesThem() throws IOException {
    store.saveCorners(corners(1));
    leftover(Request.SCAN, "a");
    leftover(Request.SCAN, "seen:2");
    leftover(Request.SCAN, "c");
    replay(List.of(), null);
    assertArrayEquals(corners(1), seeds.get(0));
    assertArrayEquals(corners(1), seeds.get(1));
    assertArrayEquals(corners(2), seeds.get(2));
    assertArrayEquals(corners(2), store.loadCorners());
  }

  @Test
  public void waitingCapturesKeepTheirFallbackAndPreferIt() throws IOException {
    store.saveCorners(corners(1));
    File busy = leftover(Request.SCAN, "busy");
    leftover(Request.SCAN, "b");
    replay(List.of(), null);
    for (BatchCaptureStore.Entry e : store.leftovers()) {
      assertArrayEquals(corners(1), e.fallback());
    }
    store.saveCorners(corners(2)); // the next session
    seeds.clear();
    Files.write(busy.toPath(), "a".getBytes(StandardCharsets.UTF_8));
    replay(List.of(), null);
    assertArrayEquals(corners(1), seeds.get(0));
    assertArrayEquals(corners(1), seeds.get(1));
  }

  @Test
  public void unreadableSidecarCountsAsLost() throws IOException {
    File f = leftover(Request.SCAN, "a");
    Files.write(new File(f.getPath() + ".json").toPath(), new byte[0]);
    assertEquals(1, replay(List.of(), null).lost());
    assertFalse(f.exists());
    assertTrue(setAside(f).isFile());
  }

  @Test
  public void replayWithoutLeftoversChangesNothing() {
    assertEquals(List.of(List.of("a")), replay(List.of(List.of("a")), "a").documents());
    assertNull(saved);
  }
}
