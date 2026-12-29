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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Documents → pages model of the voice batch scan mode, and the rules of "scan" / "suite" /
 * "annule" / "refais". Pure Java, generic over the page type {@code P} and the type {@code H} of
 * the handle of an exported document (what is needed to un-export it).
 *
 * <p>Only the last document can be open. A document is closed (and has to be exported by the
 * caller) when the first page of the next document is saved, or by {@link #closeOpen()}. Undoing
 * the only page of the open document reopens the previous one.
 *
 * <p>Not thread-safe: use from the single processing (executor) thread only, in the order of the
 * commands. The caller owns all side effects (files, export); this class only decides.
 */
public final class BatchDocumentStack<P, H> {

  /** What the user asked for. */
  public enum Request {
    /** "scan": start a new document. */
    SCAN,
    /** "suite": append to the open document, a new document if there is none. */
    SUITE,
    /** "refais". */
    REFAIS
  }

  /** What a capture attempt does to the documents once it is saved. */
  public enum Kind {
    /** First page of a new document (closes the open one). */
    NEW,
    /** Appended to the open document. */
    APPEND,
    /** Replaces the last page of the open document. */
    REPLACE
  }

  /** Outcome of {@link #undo()}. */
  public enum UndoKind {
    /** There is no page. */
    NOTHING,
    /** The last attempt failed: nothing deleted, the next undo removes the last page. */
    ARMED,
    /** The last page was removed. */
    REMOVED
  }

  private enum Event {
    NONE,
    SAVED,
    FAILED,
    /** Failed, and "annule" already answered {@link UndoKind#ARMED}. */
    ARMED,
    UNDONE
  }

  /** A document; created and owned by the stack, handed out to the caller for export. */
  public static final class Document<P, H> {
    private final List<P> pages = new ArrayList<>();
    private H handle;

    /** A snapshot of the pages, in order. */
    public List<P> pages() {
      return Collections.unmodifiableList(new ArrayList<>(pages));
    }

    public int pageCount() {
      return pages.size();
    }

    /** What the caller recorded with {@link #setHandle}; {@code null} if not exported. */
    public H handle() {
      return handle;
    }

    public void setHandle(H handle) {
      this.handle = handle;
    }
  }

  /**
   * Result of {@link #commit}.
   *
   * @param closed the document closed by the commit (to export), or {@code null}
   * @param replaced the page replaced by the commit (to delete), or {@code null}
   * @param current the document the page belongs to
   * @param pageNumber 1-based position of the page in its document
   * @param demoted pages that no longer need the in-memory data kept for a single-page document:
   *     the new page and, when the document just reached two pages, its first page (empty for a
   *     single-page document). May contain a page already demoted by an earlier commit.
   */
  public record Commit<P, H>(
      Document<P, H> closed, P replaced, Document<P, H> current, int pageNumber, List<P> demoted) {}

  /**
   * Result of {@link #undo()}.
   *
   * @param kind what happened
   * @param removed the removed page (to delete), only for {@link UndoKind#REMOVED}
   * @param reopened the document reopened because the open one became empty, or {@code null}
   * @param reopenedHandle its export handle (to un-export), or {@code null} if it was not exported
   */
  public record Undo<P, H>(UndoKind kind, P removed, Document<P, H> reopened, H reopenedHandle) {}

  /** Page counters for the UI. */
  public record Counts(int totalPages, int documentNumber, int currentPageCount) {}

  private final List<Document<P, H>> documents = new ArrayList<>();
  private Event lastEvent = Event.NONE;
  private Kind lastFailedKind = Kind.NEW;
  // Only the last document can be open.
  private boolean lastOpen;
  // Set by undo(): the removed page was the first of its document (the document was dropped).
  private boolean undoneFirstPage;

  // ---- planning ----

  /** Resolves a request to what the next capture does. Does not change the state. */
  public Kind plan(Request request) {
    switch (request) {
      case SCAN:
        return Kind.NEW;
      case REFAIS:
        switch (lastEvent) {
          case SAVED:
            return normalize(Kind.REPLACE);
          case FAILED:
          case ARMED:
            return normalize(lastFailedKind);
          case UNDONE:
            // The undone page started a document that was dropped (undo reopened the previous
            // one): the retake starts that document again instead of growing the previous one.
            return undoneFirstPage ? Kind.NEW : normalize(Kind.APPEND);
          default: // nothing yet: as "suite"
            return normalize(Kind.APPEND);
        }
      default: // SUITE
        // A failed "scan" already ended the previous document for the user: the next page must not
        // land in it
        if ((lastEvent == Event.FAILED || lastEvent == Event.ARMED) && lastFailedKind == Kind.NEW) {
          return Kind.NEW;
        }
        return normalize(Kind.APPEND);
    }
  }

  /** Falls back to the nearest possible kind when there is no open document / no page. */
  private Kind normalize(Kind wanted) {
    Document<P, H> open = openDocument();
    if (open == null) return Kind.NEW;
    if (wanted == Kind.REPLACE && open.pages.isEmpty()) return Kind.NEW;
    return wanted;
  }

  // ---- outcome of an attempt ----

  /**
   * A page of {@code kind} (from {@link #plan}) was saved.
   *
   * @return what the caller has to export / delete
   */
  public Commit<P, H> commit(Kind kind, P page) {
    lastEvent = Event.SAVED;
    Document<P, H> open = openDocument();
    Kind effective = normalize(kind);
    Document<P, H> closed = null;
    P replaced = null;
    Document<P, H> current;
    if (effective == Kind.NEW) {
      closed = open;
      current = new Document<>();
      documents.add(current);
      lastOpen = true;
      current.pages.add(page);
    } else if (effective == Kind.APPEND) {
      current = open;
      current.pages.add(page);
    } else {
      current = open;
      replaced = current.pages.set(current.pages.size() - 1, page);
    }
    int n = current.pages.size();
    List<P> demoted = new ArrayList<>(2);
    if (n >= 2) {
      // The first page loses its in-memory data when the second arrives, new pages never get any
      demoted.add(current.pages.get(n - 1));
      if (n == 2) demoted.add(current.pages.get(0));
    }
    return new Commit<>(closed, replaced, current, n, demoted);
  }

  /** An attempt of {@code kind} (from {@link #plan}) failed (capture or processing). */
  public void fail(Kind kind) {
    lastEvent = Event.FAILED;
    lastFailedKind = kind;
  }

  // ---- undo ----

  /**
   * "annule": exact inverse of the last action. After a failed attempt the first call deletes
   * nothing ({@link UndoKind#ARMED}); the next one removes the last page. If the open document
   * becomes empty it is dropped and the previous one is reopened (its handle is returned so the
   * caller can un-export it; the pages stay).
   */
  public Undo<P, H> undo() {
    if (documents.isEmpty()) return new Undo<>(UndoKind.NOTHING, null, null, null);
    if (lastEvent == Event.FAILED) {
      lastEvent = Event.ARMED;
      return new Undo<>(UndoKind.ARMED, null, null, null);
    }
    lastEvent = Event.UNDONE;
    Document<P, H> reopened = null;
    H reopenedHandle = null;
    // The last document is always open here: only closeOpen() closes it, when leaving the screen.
    Document<P, H> doc = documents.get(documents.size() - 1);
    P removed = doc.pages.remove(doc.pages.size() - 1);
    undoneFirstPage = doc.pages.isEmpty();
    if (doc.pages.isEmpty()) {
      documents.remove(documents.size() - 1);
      lastOpen = !documents.isEmpty();
      if (lastOpen) {
        reopened = documents.get(documents.size() - 1);
        reopenedHandle = reopened.handle;
        reopened.handle = null;
      }
    }
    return new Undo<>(UndoKind.REMOVED, removed, reopened, reopenedHandle);
  }

  // ---- closing ----

  /** Closes the open document ("terminé"). @return it (to export), or {@code null} if none */
  public Document<P, H> closeOpen() {
    Document<P, H> open = openDocument();
    lastOpen = false;
    return open;
  }

  /**
   * Closed documents whose export has not succeeded (no handle), oldest first. Includes a document
   * just closed by {@link #commit} or {@link #closeOpen()} and not exported yet; excludes the open
   * document (also one reopened by undo). The caller retries them once per close event.
   */
  public List<Document<P, H>> pendingExports() {
    List<Document<P, H>> pending = new ArrayList<>();
    int closedCount = lastOpen ? documents.size() - 1 : documents.size();
    for (int i = 0; i < closedCount; i++) {
      Document<P, H> d = documents.get(i);
      if (d.handle == null) pending.add(d);
    }
    return pending;
  }

  /**
   * All documents of this session not exported (no handle), oldest first: the open one (also one
   * reopened by undo) and {@link #pendingExports()}. What the recovery journal has to mirror.
   */
  public List<Document<P, H>> unexportedDocuments() {
    List<Document<P, H>> list = new ArrayList<>();
    for (Document<P, H> d : documents) {
      if (d.handle == null && !d.pages.isEmpty()) list.add(d);
    }
    return list;
  }

  /** A snapshot of all documents of this session, exported or not, oldest first. */
  public List<Document<P, H>> documents() {
    return Collections.unmodifiableList(new ArrayList<>(documents));
  }

  /**
   * The last page of the document "suite" would append to, or {@code null} if it would start a new
   * one. What the recovery needs to know whether that document can still grow.
   */
  public P appendTargetLastPage() {
    if (plan(Request.SUITE) != Kind.APPEND) return null;
    List<P> pages = openDocument().pages;
    return pages.isEmpty() ? null : pages.get(pages.size() - 1);
  }

  // ---- state for the UI ----

  /** The open document, or {@code null}. */
  private Document<P, H> openDocument() {
    return lastOpen ? documents.get(documents.size() - 1) : null;
  }

  /** 1-based number of the last document (0 if there is none). */
  public int documentNumber() {
    return documents.size();
  }

  /** Pages of the last document. */
  public int currentPageCount() {
    return documents.isEmpty() ? 0 : documents.get(documents.size() - 1).pages.size();
  }

  /** Pages of all documents. */
  public int totalPages() {
    int n = 0;
    for (Document<P, H> d : documents) n += d.pages.size();
    return n;
  }

  /** All counters at once. */
  public Counts snapshot() {
    return new Counts(totalPages(), documentNumber(), currentPageCount());
  }
}
