package de.schliweb.makeacopy.batch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import de.schliweb.makeacopy.batch.BatchDocumentStack.Commit;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Counts;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Document;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Kind;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Request;
import de.schliweb.makeacopy.batch.BatchDocumentStack.Undo;
import de.schliweb.makeacopy.batch.BatchDocumentStack.UndoKind;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

public class BatchDocumentStackTest {

  private BatchDocumentStack<String, String> stack;

  @Before
  public void setUp() {
    stack = new BatchDocumentStack<>();
  }

  /** Plans {@code request} and commits a page saved successfully. */
  private Commit<String, String> save(Request request, String page) {
    return stack.commit(stack.plan(request), page);
  }

  private void failAttempt(Request request) {
    stack.fail(stack.plan(request));
  }

  @Test
  public void emptyStack() {
    assertEquals(new Counts(0, 0, 0), stack.snapshot());
    assertNull(stack.closeOpen());
    assertEquals(UndoKind.NOTHING, stack.undo().kind());
    assertEquals(Kind.NEW, stack.plan(Request.SCAN));
    assertEquals(Kind.NEW, stack.plan(Request.SUITE));
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
  }

  @Test
  public void scanOnlyKeepsOneFilePerPage() {
    Commit<String, String> c1 = save(Request.SCAN, "a");
    assertNull(c1.closed());
    Commit<String, String> c2 = save(Request.SCAN, "b");
    assertEquals(List.of("a"), c2.closed().pages());
    Commit<String, String> c3 = save(Request.SCAN, "c");
    assertEquals(List.of("b"), c3.closed().pages());
    assertEquals(3, stack.documentNumber());
    assertEquals(1, stack.currentPageCount());
    assertEquals(3, stack.totalPages());
    assertTrue(c1.demoted().isEmpty());
    assertTrue(c2.demoted().isEmpty());
    assertTrue(c3.demoted().isEmpty());
  }

  @Test
  public void suiteAppendsToOpenDocument() {
    save(Request.SCAN, "a");
    Commit<String, String> c = save(Request.SUITE, "b");
    assertNull(c.closed());
    assertEquals(2, c.pageNumber());
    // first page loses its in-memory data when the second arrives, then each new page
    assertEquals(List.of("b", "a"), c.demoted());
    assertEquals(List.of("c"), save(Request.SUITE, "c").demoted());
    assertEquals(1, stack.documentNumber());
    assertEquals(3, stack.currentPageCount());
    Commit<String, String> next = save(Request.SCAN, "d");
    assertEquals(List.of("a", "b", "c"), next.closed().pages());
    assertEquals(2, stack.documentNumber());
    assertEquals(1, stack.currentPageCount());
  }

  @Test
  public void suiteWithoutDocumentBehavesLikeScan() {
    assertEquals(Kind.NEW, stack.plan(Request.SUITE));
    Commit<String, String> c = save(Request.SUITE, "a");
    assertNull(c.closed());
    assertEquals(1, c.pageNumber());
    assertEquals(1, stack.documentNumber());
  }

  @Test
  public void documentClosesOnlyWhenNextDocumentFirstPageIsSaved() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    failAttempt(Request.SCAN); // failed scan: previous document stays open until a page is saved
    assertEquals(List.of(), stack.pendingExports());
    assertEquals(2, stack.currentPageCount());
  }

  @Test
  public void suiteAfterFailedScanStartsANewDocument() {
    save(Request.SCAN, "a");
    failAttempt(Request.SCAN);
    assertNull(stack.appendTargetLastPage());
    assertEquals(Kind.NEW, stack.plan(Request.SUITE));
    Commit<String, String> c = save(Request.SUITE, "b");
    assertEquals(List.of("a"), c.closed().pages());
    assertEquals(List.of("b"), c.current().pages());
    assertEquals("b", stack.appendTargetLastPage());
  }

  @Test
  public void suiteAfterArmedUndoOfFailedScanStartsANewDocument() {
    save(Request.SCAN, "a");
    failAttempt(Request.SCAN);
    stack.undo();
    assertEquals(Kind.NEW, stack.plan(Request.SUITE));
  }

  @Test
  public void suiteAfterFailedAppendStillAppends() {
    save(Request.SCAN, "a");
    failAttempt(Request.SUITE);
    assertEquals("a", stack.appendTargetLastPage());
    assertEquals(List.of("a", "b"), save(Request.SUITE, "b").current().pages());
  }

  @Test
  public void twoFailuresInARowKeepTheNewDocument() {
    save(Request.SCAN, "a");
    failAttempt(Request.SCAN);
    failAttempt(Request.SUITE);
    assertEquals(Kind.NEW, stack.plan(Request.SUITE));
    assertEquals(List.of("b"), save(Request.SUITE, "b").current().pages());
  }

  @Test
  public void suiteAfterFailedScanWithoutDocumentIsNew() {
    failAttempt(Request.SCAN);
    assertNull(stack.appendTargetLastPage());
    assertNull(save(Request.SUITE, "a").closed());
    assertEquals(1, stack.documents().size());
  }

  @Test
  public void closeOpenAtExit() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    Document<String, String> d = stack.closeOpen();
    assertEquals(List.of("a", "b"), d.pages());
    assertNull(stack.closeOpen());
    // closed: the next page starts a new document
    assertEquals(Kind.NEW, stack.plan(Request.SUITE));
  }

  @Test
  public void undoRemovesLastPageOfOpenDocument() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    Undo<String, String> u = stack.undo();
    assertEquals(UndoKind.REMOVED, u.kind());
    assertEquals("b", u.removed());
    assertNull(u.reopened());
    assertEquals(1, stack.currentPageCount());
    assertEquals(Kind.APPEND, stack.plan(Request.SUITE));
  }

  @Test
  public void undoOfOnlyPageReopensPreviousDocument() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    Document<String, String> closed = save(Request.SCAN, "c").closed();
    closed.setHandle("exported-ab");

    Undo<String, String> u = stack.undo();
    assertEquals(UndoKind.REMOVED, u.kind());
    assertEquals("c", u.removed());
    assertSame(closed, u.reopened());
    assertEquals("exported-ab", u.reopenedHandle());
    assertNull(closed.handle());
    assertEquals(Kind.APPEND, stack.plan(Request.SUITE));
    assertEquals(1, stack.documentNumber());
    assertEquals(2, stack.currentPageCount());
    // pages kept: appending continues the reopened document, which closes again later
    save(Request.SUITE, "d");
    assertEquals(List.of("a", "b", "d"), save(Request.SCAN, "e").closed().pages());
  }

  @Test
  public void undoReopenOfNotExportedDocumentHasNoHandle() {
    save(Request.SCAN, "a");
    save(Request.SCAN, "b"); // "a" closed, export failed: no handle
    Undo<String, String> u = stack.undo();
    assertEquals("b", u.removed());
    assertEquals(1, stack.documentNumber());
    assertNull(u.reopenedHandle());
    assertEquals(Kind.APPEND, stack.plan(Request.SUITE));
  }

  @Test
  public void undoOfLastPageEmptiesStack() {
    save(Request.SCAN, "a");
    Undo<String, String> u = stack.undo();
    assertEquals("a", u.removed());
    assertNull(u.reopened());
    assertEquals(new Counts(0, 0, 0), stack.snapshot());
    assertEquals(UndoKind.NOTHING, stack.undo().kind());
  }

  @Test
  public void undoAfterFailureDeletesNothingFirst() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    failAttempt(Request.SUITE);
    assertEquals(UndoKind.ARMED, stack.undo().kind());
    assertEquals(2, stack.currentPageCount());
    Undo<String, String> u = stack.undo();
    assertEquals(UndoKind.REMOVED, u.kind());
    assertEquals("b", u.removed());
  }

  @Test
  public void undoAfterFailureOnEmptyStackIsNothing() {
    failAttempt(Request.SCAN);
    assertEquals(UndoKind.NOTHING, stack.undo().kind());
  }

  @Test
  public void refaisAfterSavedReplacesLastPageOfItsDocument() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    assertEquals(Kind.REPLACE, stack.plan(Request.REFAIS));
    Commit<String, String> c = save(Request.REFAIS, "b2");
    assertEquals("b", c.replaced());
    assertNull(c.closed());
    assertEquals(2, c.pageNumber());
    assertEquals(List.of("a", "b2"), c.current().pages());
    assertEquals(2, stack.totalPages());
  }

  @Test
  public void refaisAfterSavedFirstPageReplacesIt() {
    save(Request.SCAN, "a");
    Commit<String, String> c = save(Request.REFAIS, "a2");
    assertEquals("a", c.replaced());
    assertEquals(1, stack.documentNumber());
    assertEquals(List.of("a2"), c.current().pages());
    assertTrue(c.demoted().isEmpty()); // single page keeps its in-memory data
  }

  @Test
  public void refaisAfterFailedScanRetriesAsNewDocument() {
    save(Request.SCAN, "a");
    failAttempt(Request.SCAN);
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
    Commit<String, String> c = save(Request.REFAIS, "b");
    assertEquals(List.of("a"), c.closed().pages());
    assertNull(c.replaced());
  }

  @Test
  public void refaisAfterFailedSuiteRetriesAsAppend() {
    save(Request.SCAN, "a");
    failAttempt(Request.SUITE);
    assertEquals(Kind.APPEND, stack.plan(Request.REFAIS));
    assertEquals(List.of("a", "b"), save(Request.REFAIS, "b").current().pages());
  }

  @Test
  public void refaisAfterFailedRefaisRetriesReplace() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    stack.fail(stack.plan(Request.REFAIS));
    assertEquals(Kind.REPLACE, stack.plan(Request.REFAIS));
  }

  @Test
  public void refaisAfterUndoAppendsToOpenDocument() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    save(Request.SUITE, "c");
    stack.undo();
    assertEquals(Kind.APPEND, stack.plan(Request.REFAIS));
    assertEquals(List.of("a", "b", "c2"), save(Request.REFAIS, "c2").current().pages());
  }

  @Test
  public void refaisAfterUndoOfLastPageWithOnlyOneDocumentStartsNewDocument() {
    save(Request.SCAN, "a");
    stack.undo();
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
    save(Request.REFAIS, "b");
    assertEquals(1, stack.documentNumber());
  }

  @Test
  public void refaisAfterUndoReopeningPreviousDocumentStartsANewOne() {
    save(Request.SCAN, "a");
    save(Request.SCAN, "b");
    stack.undo(); // "a" document reopened, "b" was the first page of its document
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
    Commit<String, String> c = save(Request.REFAIS, "b2");
    assertEquals(List.of("a"), c.closed().pages());
    assertEquals(List.of("b2"), c.current().pages());
  }

  @Test
  public void refaisAfterArmedUndoRetriesFailedKind() {
    save(Request.SCAN, "a");
    failAttempt(Request.SUITE);
    stack.undo(); // armed, nothing deleted
    assertEquals(Kind.APPEND, stack.plan(Request.REFAIS));
  }

  @Test
  public void refaisAfterArmedUndoOfFailedScanRetriesAsNew() {
    save(Request.SCAN, "a");
    failAttempt(Request.SCAN);
    stack.undo(); // armed, nothing deleted
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
  }

  @Test
  public void demotedPagesOfTwoPageDocument() {
    save(Request.SCAN, "a");
    Commit<String, String> c = save(Request.SUITE, "b");
    assertEquals(List.of("b", "a"), c.demoted());
    // replacing the last page of a two-page document demotes the new page again
    assertEquals(List.of("b2", "a"), save(Request.REFAIS, "b2").demoted());
  }

  @Test
  public void counters() {
    save(Request.SCAN, "a");
    save(Request.SUITE, "b");
    save(Request.SCAN, "c");
    assertEquals(2, stack.documentNumber());
    assertEquals(1, stack.currentPageCount());
    assertEquals(3, stack.totalPages());
    assertEquals(new Counts(3, 2, 1), stack.snapshot());
  }

  @Test
  public void pendingExportsListsClosedDocumentsWithoutHandle() {
    assertTrue(stack.pendingExports().isEmpty());
    save(Request.SCAN, "a");
    assertTrue("open document is not pending", stack.pendingExports().isEmpty());
    Commit<String, String> c2 = save(Request.SCAN, "b");
    assertEquals(List.of(c2.closed()), stack.pendingExports());
    Commit<String, String> c3 = save(Request.SCAN, "c");
    assertEquals(List.of(c2.closed(), c3.closed()), stack.pendingExports());
    c2.closed().setHandle("h");
    assertEquals(List.of(c3.closed()), stack.pendingExports());
    Document<String, String> last = stack.closeOpen();
    assertEquals(List.of(c3.closed(), last), stack.pendingExports());
    c3.closed().setHandle("h");
    last.setHandle("h");
    assertTrue(stack.pendingExports().isEmpty());
  }

  @Test
  public void reopenedDocumentIsNotPending() {
    save(Request.SCAN, "a");
    Commit<String, String> c2 = save(Request.SCAN, "b");
    assertEquals(List.of(c2.closed()), stack.pendingExports());
    Undo<String, String> u = stack.undo();
    assertSame(c2.closed(), u.reopened());
    assertTrue(stack.pendingExports().isEmpty());
    // closed again by the next document: pending again
    Commit<String, String> c3 = save(Request.SCAN, "c");
    assertEquals(List.of(c3.closed()), stack.pendingExports());
  }

  @Test
  public void refaisAfterUndoOfFirstPageStartsItsDocumentAgain() {
    save(Request.SCAN, "a1");
    save(Request.SUITE, "a2");
    save(Request.SCAN, "b1");
    assertEquals(UndoKind.REMOVED, stack.undo().kind());
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
    Commit<String, String> c = save(Request.REFAIS, "b1bis");
    assertEquals(List.of("a1", "a2"), c.closed().pages());
    assertEquals(List.of("b1bis"), c.current().pages());
    assertEquals(2, stack.documentNumber());
  }

  @Test
  public void refaisAfterUndoOfLaterPageAppends() {
    save(Request.SCAN, "a1");
    save(Request.SUITE, "a2");
    save(Request.SUITE, "a3");
    assertEquals(UndoKind.REMOVED, stack.undo().kind());
    assertEquals(Kind.APPEND, stack.plan(Request.REFAIS));
    Commit<String, String> c = save(Request.REFAIS, "a3bis");
    assertEquals(List.of("a1", "a2", "a3bis"), c.current().pages());
  }

  @Test
  public void refaisAfterUndoOfOnlyPageIsNew() {
    save(Request.SCAN, "a1");
    assertEquals(UndoKind.REMOVED, stack.undo().kind());
    assertEquals(Kind.NEW, stack.plan(Request.REFAIS));
  }

  @Test
  public void unexportedDocumentsCoverOpenAndClosedWithoutHandle() {
    assertTrue(stack.unexportedDocuments().isEmpty());
    Commit<String, String> c1 = save(Request.SCAN, "a");
    assertEquals(1, stack.unexportedDocuments().size());
    Commit<String, String> c2 = save(Request.SCAN, "b");
    assertEquals(2, stack.unexportedDocuments().size());
    c2.closed().setHandle("h");
    List<Document<String, String>> u = stack.unexportedDocuments();
    assertEquals(1, u.size());
    assertEquals(List.of("b"), u.get(0).pages());
    stack.closeOpen();
    assertEquals(1, stack.unexportedDocuments().size());
    stack.unexportedDocuments().get(0).setHandle("h2");
    assertTrue(stack.unexportedDocuments().isEmpty());
    assertSame(c1.current(), c2.closed());
  }

  @Test
  public void undoReopeningADocumentMakesItUnexportedAgain() {
    Commit<String, String> c1 = save(Request.SCAN, "a");
    Commit<String, String> c2 = save(Request.SCAN, "b");
    c2.closed().setHandle("h");
    assertEquals(1, stack.unexportedDocuments().size());
    stack.undo();
    assertEquals(List.of(List.of("a")), pagesOf(stack.unexportedDocuments()));
    assertNull(c1.current().handle());
  }

  private static List<List<String>> pagesOf(List<Document<String, String>> docs) {
    return docs.stream().map(Document::pages).toList();
  }
}
