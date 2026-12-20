/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class VoiceCommandTest {

  @Test
  public void parsesSingleCommands() {
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"text\" : \"scan\"}"));
    assertEquals(VoiceCommand.ANNULE, VoiceCommand.parse("{\"text\":\"annule\"}"));
    assertEquals(VoiceCommand.SUITE, VoiceCommand.parse("{\"text\" : \"suite\"}"));
    assertEquals(VoiceCommand.REFAIS, VoiceCommand.parse("{ \"text\" : \"refais\" }"));
    assertEquals(VoiceCommand.PAUSE, VoiceCommand.parse("{\"text\" : \"pause\"}"));
    assertEquals(VoiceCommand.REPRENDS, VoiceCommand.parse("{\"text\" : \"reprends\"}"));
  }

  @Test
  public void parsesTermineWithAndWithoutAccent() {
    assertEquals(VoiceCommand.TERMINE, VoiceCommand.parse("{\"text\" : \"terminé\"}"));
    assertEquals(VoiceCommand.TERMINE, VoiceCommand.parse("{\"text\" : \"termine\"}"));
  }

  @Test
  public void suiteHasTwoWords() {
    assertEquals(VoiceCommand.SUITE, VoiceCommand.parse("{\"text\" : \"ajoute\"}"));
    assertEquals(VoiceCommand.SUITE, VoiceCommand.parse("{\"text\" : \"  Ajoute \"}"));
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"text\" : \"ajoute scan\"}"));
    assertEquals(VoiceCommand.SUITE, VoiceCommand.parse("{\"text\" : \"scan suite\"}"));
  }

  @Test
  public void handlesWhitespaceAndCase() {
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"text\" : \"  Scan  \"}"));
  }

  @Test
  public void multipleWordsTakeLastKnownCommand() {
    assertEquals(VoiceCommand.REFAIS, VoiceCommand.parse("{\"text\" : \"scan [unk] refais\"}"));
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"text\" : \"scan [unk]\"}"));
  }

  @Test
  public void ignoresUnknownEmptyAndInvalid() {
    assertNull(VoiceCommand.parse("{\"text\" : \"[unk]\"}"));
    assertNull(VoiceCommand.parse("{\"text\" : \"\"}"));
    assertNull(VoiceCommand.parse("{\"partial\" : \"scan\"}"));
    assertNull(VoiceCommand.parse(""));
    assertNull(VoiceCommand.parse(null));
  }

  @Test
  public void grammarContainsEveryCommandWordAndUnk() {
    String g = VoiceCommand.GRAMMAR_JSON;
    for (String w : new String[] {"scan", "suite", "ajoute", "annule", "refais", "pause", "reprends", "terminé"}) {
      org.junit.Assert.assertTrue(w, g.contains("\"" + w + "\""));
    }
    org.junit.Assert.assertTrue(g.contains("\"[unk]\""));
    org.junit.Assert.assertTrue(g.startsWith("[") && g.endsWith("]"));
  }
}
