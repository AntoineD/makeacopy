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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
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
  private int savesLeft = Integer.MAX_VALUE;
  private String killAfterSaving; // a page name: the process dies once it is in the journal
  // Page ids come from the photo names as in the app; the tests name pages after the photo content
  private final Map<String, String> names = new HashMap<>();
  private final Map<String, String> ids = new HashMap<>();

  @Before
  public void setUp() {
    store = new BatchCaptureStore(new File(tmp.getRoot(), "captures"));
  }

  /** A capture queued by a process that died. */
  private File leftover(Request request, String pageId) throws IOException {
    File f = shot(request, AUTO, pageId);
    store.simulateProcessDeath(f);
    return f;
  }

  /** A live capture with its picture. */
  private File shot(Request request, CropSpec crop, String content) throws IOException {
    File f = store.create(request, crop);
    Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    return f;
  }

  private File shotKept(Request request, String content, String follows) throws IOException {
    File f = shot(request, AUTO, content);
    store.keep(f, follows == null ? null : ids.getOrDefault(follows, follows));
    return f;
  }

  /** The page id the capture will get, under the name {@code content}. */
  private String register(File f, String content) {
    String id = BatchCaptureStore.pageId(f);
    names.put(id, content);
    ids.put(content, id);
    return id;
  }

  /**
   * Replays; a page is named after its photo's content. "bad…" fails for good, "busy…" for now,
   * "boom" throws; "seen:x" detects corners filled with x and gives the page x.
   */
  private BatchCaptureStore.Replay replay(List<List<String>> docs, String openId) {
    BatchCaptureStore.Replay r =
        store.replay(
            raw(docs),
            openId == null ? null : ids.getOrDefault(openId, openId),
            (e, fallback) -> {
              try {
                String name =
                    new String(Files.readAllBytes(e.photo().toPath()), StandardCharsets.UTF_8);
                processed.add(name);
                seeds.add(fallback);
                if (name.equals("boom")) throw new IllegalStateException(name);
                if (name.startsWith("bad")) {
                  return new BatchCaptureStore.Result(null, true, fallback);
                }
                if (name.startsWith("busy")) {
                  return new BatchCaptureStore.Result(null, false, fallback);
                }
                double[][] seen = fallback;
                if (name.startsWith("seen:")) {
                  name = name.substring("seen:".length());
                  seen = corners(Double.parseDouble(name));
                }
                return new BatchCaptureStore.Result(register(e.photo(), name), false, seen);
              } catch (IOException ex) {
                throw new UncheckedIOException(ex);
              }
            },
            id -> deleted.add(names.getOrDefault(id, id)),
            (d, open) -> {
              if (saveFails || savesLeft-- <= 0) return false;
              saved = named(d);
              savedOpen = open;
              if (saved.stream().anyMatch(doc -> doc.contains(killAfterSaving))) {
                throw new Kill();
              }
              return true;
            });
    return new BatchCaptureStore.Replay(
        named(r.documents()), r.lost(), r.waiting(), named(r.held()));
  }

  private static final class Kill extends RuntimeException {}

  private List<List<String>> named(List<List<String>> docs) {
    return docs.stream()
        .map(d -> d.stream().map(id -> names.getOrDefault(id, id)).toList())
        .toList();
  }

  private List<List<String>> raw(List<List<String>> docs) {
    return docs.stream()
        .map(d -> d.stream().map(n -> ids.getOrDefault(n, n)).toList())
        .toList();
  }

  private static void rewrite(File photo, String content) throws IOException {
    Files.write(photo.toPath(), content.getBytes(StandardCharsets.UTF_8));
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
    store.simulateProcessDeath(second);
    store.simulateProcessDeath(first);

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
    store.simulateProcessDeath(empty);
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
    store.simulateProcessDeath(f);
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
    assertEquals(List.of(List.of("a")), r.held());
    assertEquals(List.of("b"), processed);
    assertEquals(first, store.leftovers().get(0).photo());
    assertEquals(2, store.leftovers().size());
  }

  @Test
  public void failedSaveDeletesNoReplacedPageAndCountsNoLoss() throws IOException {
    leftover(Request.SUITE, "b");
    leftover(Request.REFAIS, "b2");
    savesLeft = 2; // the one after placing, then that of "b"
    BatchCaptureStore.Replay r = replay(List.of(), null);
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
      store.simulateProcessDeath(shot(Request.SCAN, new CropSpec(CropMode.AUTO, null, a), "a"));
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
    assertNull(savedOpen); // every capture has its place: nothing may follow the open page any more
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
  public void temporaryFailureHoldsItsDocumentAndTheOthersAreProcessed() throws IOException {
    File busy = leftover(Request.SUITE, "busy");
    leftover(Request.SUITE, "d");
    BatchCaptureStore.Replay r = replay(List.of(List.of("x"), List.of("a", "b")), "b");
    assertEquals(List.of(List.of("x"), List.of("a", "b", "d")), r.documents());
    assertEquals(List.of(List.of("a", "b", "d")), r.held());
    assertEquals(1, r.waiting());
    assertEquals(1, store.leftovers().get(0).attempts());

    rewrite(busy, "c");
    r = replay(r.documents(), null);
    assertEquals(List.of(List.of("x"), List.of("a", "b", "c", "d")), r.documents());
    assertTrue(r.held().isEmpty());
    assertTrue(store.leftovers().isEmpty());
  }

  @Test
  public void capturesThatAllFailWaitAndKeepTheirOrder() throws IOException {
    File c = leftover(Request.SUITE, "busy c");
    File d = leftover(Request.SUITE, "busy d");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "a");
    assertEquals(List.of(List.of("a")), r.documents());
    assertEquals(List.of(List.of("a")), r.held());
    assertEquals(2, r.waiting());
    rewrite(c, "c");
    rewrite(d, "d");
    assertEquals(List.of(List.of("a", "c", "d")), replay(r.documents(), null).documents());
  }

  @Test
  public void boomIsAPassingFailure() throws IOException {
    leftover(Request.SUITE, "boom");
    BatchCaptureStore.Replay r = replay(List.of(List.of("x"), List.of("a")), "a");
    assertEquals(List.of(List.of("x"), List.of("a")), r.documents());
    assertEquals(List.of(List.of("a")), r.held());
    assertEquals(1, r.waiting());
  }

  @Test
  public void repeatedTemporaryFailureIsSetAsideAndReleasesTheDocument() throws IOException {
    File f = leftover(Request.SUITE, "busy");
    leftover(Request.SUITE, "b");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "a");
    for (int i = 0; i < 3; i++) {
      assertEquals(List.of(List.of("a", "b")), r.held());
      r = replay(r.documents(), null);
    }
    r = replay(r.documents(), null);
    assertEquals(1, r.lost());
    assertEquals(0, r.waiting());
    assertTrue(r.held().isEmpty());
    assertEquals(List.of(List.of("a", "b")), r.documents());
    assertTrue(setAside(f).isFile());
    assertTrue(store.leftovers().isEmpty());
  }

  /** The follower of a capture that is given up takes its place. */
  @Test
  public void followersOfACaptureSetAsideAreLinkedToItsPlace() throws IOException {
    File c = leftover(Request.SUITE, "busy c");
    File d = leftover(Request.SUITE, "busy d");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a"), List.of("x")), "x");
    for (int i = 0; i < 3; i++) store.markAttempt(store.leftovers().get(0));
    store.markAttempt(store.leftovers().get(0));
    r = replay(r.documents(), null);
    assertEquals(1, r.lost());
    assertTrue(setAside(c).isFile());
    assertEquals(ids.getOrDefault("x", "x"), store.leftovers().get(0).follows());
    rewrite(d, "d");
    assertEquals(
        List.of(List.of("a"), List.of("x", "d")), replay(r.documents(), null).documents());
  }

  /** "suite" kept from document 1 while document 2 was open. */
  @Test
  public void keptPageGoesBackIntoItsOwnDocument() throws IOException {
    shotKept(Request.SUITE, "late", "a");
    assertEquals(
        List.of(List.of("a", "late", "b"), List.of("z")),
        replay(List.of(List.of("a", "b"), List.of("z")), "z").documents());
  }

  @Test
  public void keptPageOfAnExportedDocumentGetsItsOwn() throws IOException {
    shotKept(Request.SUITE, "late", "gone");
    assertEquals(
        List.of(List.of("z"), List.of("late")), replay(List.of(List.of("z")), "z").documents());
  }

  @Test
  public void keptScanAndItsPagesStayOneDocument() throws IOException {
    File scan = shotKept(Request.SCAN, "s", null);
    String id = register(scan, "s");
    shotKept(Request.SUITE, "t", id);
    assertEquals(
        List.of(List.of("z"), List.of("s", "t")), replay(List.of(List.of("z")), "z").documents());
  }

  /** The first page of a document fails for now while its next pages are made. */
  @Test
  public void failedFirstPageComesBeforeThePagesThatFollowedIt() throws IOException {
    File s1 = leftover(Request.SCAN, "busy s");
    File s2 = leftover(Request.SUITE, "busy t");
    leftover(Request.SUITE, "u");
    BatchCaptureStore.Replay r = replay(List.of(List.of("z")), "z");
    assertEquals(List.of(List.of("z"), List.of("u")), r.documents());
    assertEquals(List.of(List.of("u")), r.held());
    rewrite(s1, "s");
    rewrite(s2, "t");
    r = replay(r.documents(), null);
    assertEquals(List.of(List.of("z"), List.of("s", "t", "u")), r.documents());
    assertTrue(r.held().isEmpty());
  }

  @Test
  public void waitingPagesStayInOrderWhenOnlyALaterOneSucceedsNext() throws IOException {
    File s1 = leftover(Request.SCAN, "busy s");
    File s2 = leftover(Request.SUITE, "busy t");
    leftover(Request.SUITE, "u");
    BatchCaptureStore.Replay r = replay(List.of(), null);
    rewrite(s2, "t");
    r = replay(r.documents(), null);
    assertEquals(List.of(List.of("t", "u")), r.documents());
    rewrite(s1, "s");
    assertEquals(List.of(List.of("s", "t", "u")), replay(r.documents(), null).documents());
  }

  /** Two photos kept after the same page, the first one made in this replay. */
  @Test
  public void capturesAfterTheSamePageKeepTheirOrder() throws IOException {
    shotKept(Request.SUITE, "b", "a");
    File c = shotKept(Request.REFAIS, "busy", "a");
    shotKept(Request.SUITE, "d", "a");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a", "e")), null);
    assertEquals(List.of(List.of("a", "b", "d", "e")), r.documents());
    rewrite(c, "c");
    // "c" follows the last page made before it, and does not replace it
    assertEquals(
        List.of(List.of("a", "b", "c", "d", "e")), replay(r.documents(), null).documents());
    assertTrue(deleted.isEmpty());
  }

  @Test
  public void killAfterTheSaveKeepsCapturesAfterTheSamePageInOrder() throws IOException {
    File b = shotKept(Request.SUITE, "b", "a");
    shotKept(Request.SUITE, "c", "a");
    killAfterSaving = "b";
    assertThrows(Kill.class, () -> replay(List.of(List.of("a")), null));
    assertEquals(List.of(List.of("a", "b")), saved);
    assertTrue(b.isFile());

    killAfterSaving = null;
    store = new BatchCaptureStore(b.getParentFile());
    assertEquals(List.of(List.of("a", "b", "c")), replay(saved, null).documents());
    assertEquals(List.of("b", "c"), processed);
    assertTrue(store.leftovers().isEmpty());
  }

  @Test
  public void failedSaveKeepsCapturesAfterTheSamePageInOrder() throws IOException {
    shotKept(Request.SUITE, "b", "a");
    shotKept(Request.SUITE, "c", "a");
    savesLeft = 1; // the one after placing
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), null);
    assertEquals(List.of(List.of("a")), r.documents());
    assertEquals(2, r.waiting());
    assertEquals(List.of(List.of("a")), r.held());

    savesLeft = Integer.MAX_VALUE;
    assertEquals(
        List.of(List.of("a", "b", "c")), replay(r.documents(), null).documents());
  }

  @Test
  public void retakeSupersedesTheCaptureStillWaiting() throws IOException {
    File b = leftover(Request.SUITE, "busy");
    leftover(Request.REFAIS, "b2");
    BatchCaptureStore.Replay r = replay(List.of(List.of("a")), "a");
    assertEquals(List.of(List.of("a", "b2")), r.documents());
    assertEquals(0, r.waiting());
    assertTrue(r.held().isEmpty());
    assertFalse(b.exists());
    assertTrue(deleted.isEmpty());
  }

  @Test
  public void retakeOfAFailedCaptureNeverReplacesAnEarlierPage() throws IOException {
    leftover(Request.SUITE, "b");
    leftover(Request.SUITE, "bad");
    leftover(Request.REFAIS, "c");
    assertEquals(
        List.of(List.of("a", "b", "c")), replay(List.of(List.of("a")), "a").documents());
    assertTrue(deleted.isEmpty());
  }

  @Test
  public void sidecarWithoutPlaceIsPlacedAsBefore() throws IOException {
    File old = leftover(Request.SUITE, "b");
    Files.write(
        new File(old.getPath() + ".json").toPath(),
        "{\"request\":\"SUITE\",\"mode\":\"AUTO\",\"attempts\":0}"
            .getBytes(StandardCharsets.UTF_8));
    assertEquals(List.of(List.of("a", "b")), replay(List.of(List.of("a")), "a").documents());
  }

  /** A kill after the places were written and before anything was processed. */
  @Test
  public void killBetweenPlacingAndProcessing() throws IOException {
    leftover(Request.SCAN, "s");
    leftover(Request.SUITE, "t");
    store.defer(List.of(List.of("a")), "a");
    assertEquals(
        List.of(List.of("a"), List.of("s", "t")), replay(List.of(List.of("a")), null).documents());
  }

  /** The unwritten places of a kill while placing are those of the earliest captures. */
  @Test
  public void killWhilePlacingGivesTheSamePlacesAgain() throws IOException {
    leftover(Request.SUITE, "b");
    File scan = leftover(Request.SCAN, "s");
    leftover(Request.SUITE, "t");
    store.defer(List.of(List.of("a")), "a");
    File first = store.leftovers().get(0).photo();
    Files.write(
        new File(first.getPath() + ".json").toPath(),
        "{\"request\":\"SUITE\",\"mode\":\"AUTO\",\"attempts\":0}"
            .getBytes(StandardCharsets.UTF_8));
    assertTrue(scan.isFile());
    assertEquals(
        List.of(List.of("a", "b"), List.of("s", "t")),
        replay(List.of(List.of("a")), "a").documents());
  }

  @Test
  public void killBetweenSaveAndDone() throws IOException {
    File w = leftover(Request.SUITE, "busy");
    File retake = leftover(Request.REFAIS, "b2");
    store.defer(List.of(List.of("a")), "a");
    String id = register(retake, "b2");
    // The retake is in the journal, neither photo is deleted yet
    BatchCaptureStore.Replay r = replay(List.of(List.of("a", "b2")), null);
    assertEquals(List.of(List.of("a", "b2")), r.documents());
    assertTrue(processed.isEmpty());
    assertFalse(w.exists());
    assertFalse(retake.exists());
    assertEquals(id, BatchCaptureStore.pageId(retake));
  }

  @Test
  public void cameraTemporaryFileIsKeptWhileRecentAndDeletedWhenOld() throws IOException {
    File dir = leftover(Request.SCAN, "a").getParentFile();
    File recent = new File(dir, "CameraX1234.jpg");
    File old = new File(dir, "CameraX5678.jpg");
    Files.write(recent.toPath(), new byte[] {1});
    Files.write(old.toPath(), new byte[] {1});
    assertTrue(old.setLastModified(1000));
    assertEquals(1, store.leftovers().size());
    assertTrue(recent.isFile());
    assertFalse(old.exists());
  }

  /** Without a passing failure, the documents are those the session's rules give. */
  @Test
  public void randomQueuesGiveTheSameDocumentsAsTheStack() throws IOException {
    Random random = new Random(1);
    for (int run = 0; run < 300; run++) {
      store = new BatchCaptureStore(new File(tmp.getRoot(), "run" + run + "/captures"));
      BatchDocumentStack<String, Object> stack = new BatchDocumentStack<>();
      stack.commit(BatchDocumentStack.Kind.NEW, "a");
      boolean replayed = false;
      String queue = "";
      int n = 1 + random.nextInt(6);
      for (int i = 0; i < n; i++) {
        Request request = Request.values()[random.nextInt(3)];
        boolean bad = random.nextInt(4) == 0;
        String content = (bad ? "bad" : "p") + run + "." + i;
        leftover(request, content);
        queue += request + " " + content + ", ";
        BatchDocumentStack.Kind kind = stack.plan(request);
        // A retake never replaced a page saved before the replay
        if (kind == BatchDocumentStack.Kind.REPLACE && !replayed) {
          kind = BatchDocumentStack.Kind.APPEND;
        }
        if (bad) {
          stack.fail(kind);
        } else {
          stack.commit(kind, content);
          replayed = true;
        }
      }
      List<List<String>> expected = stack.documents().stream().map(d -> d.pages()).toList();
      assertEquals(queue, expected, replay(List.of(List.of("a")), "a").documents());
    }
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
    assertEquals(
        1, store.defer(List.of(List.of(BatchCaptureStore.pageId(committed))), null).waiting());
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
    assertArrayEquals(corners(1), store.leftovers().get(0).fallback());
    store.saveCorners(corners(2)); // the next session
    seeds.clear();
    Files.write(busy.toPath(), "a".getBytes(StandardCharsets.UTF_8));
    replay(List.of(), null);
    assertArrayEquals(corners(1), seeds.get(0));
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
