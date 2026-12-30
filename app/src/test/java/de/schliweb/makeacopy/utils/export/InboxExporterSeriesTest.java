package de.schliweb.makeacopy.utils.export;

import static org.junit.Assert.assertEquals;

import java.util.Set;
import org.junit.Test;

public class InboxExporterSeriesTest {

  @Test
  public void emptyInboxKeepsBase() {
    assertEquals("b", InboxExporter.chooseSeriesBase(Set.of(), "b", ".jpg"));
  }

  @Test
  public void secondDocumentGetsOwnSeries() {
    Set<String> existing = Set.of("b_001.jpg", "b_002.jpg");
    assertEquals("b_2", InboxExporter.chooseSeriesBase(existing, "b", ".jpg"));
  }

  @Test
  public void skipsAnyCollisionAndOtherExtensions() {
    Set<String> existing = Set.of("b_003.jpg", "b_2_001.jpg", "b_001.pdf");
    assertEquals("b_3", InboxExporter.chooseSeriesBase(existing, "b", ".jpg"));
    assertEquals("b", InboxExporter.chooseSeriesBase(Set.of("b_001.pdf"), "b", ".jpg"));
  }

  @Test
  public void anyNumberOfTheSeriesCollides() {
    assertEquals("b_2", InboxExporter.chooseSeriesBase(Set.of("b_003.jpg"), "b", ".jpg"));
    assertEquals("b_2", InboxExporter.chooseSeriesBase(Set.of("b_1000.jpg"), "b", ".jpg"));
  }

  @Test
  public void shorterNumbersAndLongerNamesDoNotCollide() {
    Set<String> existing = Set.of("b_2.jpg", "b_01.jpg", "xb_001.jpg", "b_001_a.jpg");
    assertEquals("b", InboxExporter.chooseSeriesBase(existing, "b", ".jpg"));
  }
}
