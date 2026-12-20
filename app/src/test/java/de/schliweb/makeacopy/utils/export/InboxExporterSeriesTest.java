package de.schliweb.makeacopy.utils.export;

import static org.junit.Assert.assertEquals;

import java.util.Set;
import org.junit.Test;

public class InboxExporterSeriesTest {

  @Test
  public void emptyInboxKeepsBase() {
    assertEquals("b", InboxExporter.chooseSeriesBase(Set.of(), "b", 3, ".jpg"));
  }

  @Test
  public void secondDocumentGetsOwnSeries() {
    Set<String> existing = Set.of("b_001.jpg", "b_002.jpg");
    assertEquals("b_2", InboxExporter.chooseSeriesBase(existing, "b", 3, ".jpg"));
  }

  @Test
  public void skipsAnyCollisionAndOtherExtensions() {
    Set<String> existing = Set.of("b_003.jpg", "b_2_001.jpg", "b_001.pdf");
    assertEquals("b_3", InboxExporter.chooseSeriesBase(existing, "b", 3, ".jpg"));
    assertEquals("b", InboxExporter.chooseSeriesBase(Set.of("b_001.pdf"), "b", 2, ".jpg"));
  }

  @Test
  public void pageBeyondCountDoesNotCollide() {
    assertEquals("b", InboxExporter.chooseSeriesBase(Set.of("b_003.jpg"), "b", 2, ".jpg"));
  }
}
