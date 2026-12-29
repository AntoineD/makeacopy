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
  }

  @Test
  public void handlesWhitespaceAndCase() {
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"text\" : \"  Scan  \"}"));
  }

  @Test
  public void acceptsEveryCommandWordOnlyWhenAlone() {
    for (String w :
        new String[] {
          "scan", "suite", "ajoute", "annule", "refais", "pause", "reprends", "terminé"
        }) {
      org.junit.Assert.assertNotNull(w, parseText(w));
      assertNull(w, parseText("[unk] " + w));
      assertNull(w, parseText(w + " [unk]"));
      assertNull(w, parseText(w + " " + w));
    }
    assertNull(parseText("scan annule"));
    assertNull(parseText("ajoute scan"));
    assertNull(parseText("scan [unk] refais"));
  }

  @Test
  public void parsesResultWithWords() {
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse(withWords("scan", "scan", "0.98")));
    assertNull(VoiceCommand.parse(withWords("[unk] scan", "scan", "0.98")));
  }

  @Test
  public void ignoresCommandsUnderTheConfidenceThreshold() {
    assertNull(VoiceCommand.parse(withWords("scan", "scan", "0.89")));
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse(withWords("scan", "scan", "0.90")));
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse(withWords("scan", "scan", "1.0")));
  }

  @Test
  public void acceptsCommandsWithoutScore() {
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"text\":\"scan\"}"));
    assertEquals(
        VoiceCommand.SCAN,
        VoiceCommand.parse("{\"result\":[{\"word\":\"scan\"}],\"text\":\"scan\"}"));
    assertEquals(VoiceCommand.SCAN, VoiceCommand.parse("{\"result\":[],\"text\":\"scan\"}"));
  }

  @Test
  public void ignoresMalformedResults() {
    for (String json :
        new String[] {
          "{",
          "[]",
          "{}",
          "{\"text\":null}",
          "{\"result\":3,\"text\":\"scan\"}",
          "{\"result\":[3],\"text\":\"scan\"}",
          "{\"result\":[{\"conf\":\"high\"}],\"text\":\"scan\"}"
        }) {
      assertNull(json, VoiceCommand.parse(json));
    }
  }

  @Test
  public void describesLowConfidenceAsIgnored() {
    String json = withWords("annule", "annule", "0.72");
    assertEquals(
        "heard: annule(0.72) -> ignored",
        VoiceCommandListener.describe(json, VoiceCommand.parse(json)));
  }

  @Test
  public void describesAcceptedAndIgnoredResults() {
    assertEquals(
        "heard: scan(0.98) -> SCAN",
        VoiceCommandListener.describe(withWords("scan", "scan", "0.98"), VoiceCommand.SCAN));
    String two =
        "{\"result\":[{\"conf\":1.0,\"word\":\"[unk]\"},{\"conf\":0.41,\"word\":\"annule\"}],"
            + "\"text\":\"[unk] annule\"}";
    assertEquals(
        "heard: [unk](1.00) annule(0.41) -> ignored", VoiceCommandListener.describe(two, null));
    assertEquals(
        "heard: scan -> SCAN",
        VoiceCommandListener.describe("{\"text\":\"scan\"}", VoiceCommand.SCAN));
  }

  @Test
  public void describesNothingForEmptyOrMalformedResults() {
    for (String json :
        new String[] {
          null,
          "",
          "{",
          "[]",
          "{}",
          "{\"text\":\"\"}",
          "{\"text\":null}",
          "{\"result\":[{}],\"text\":\"scan\"}",
          "{\"result\":3,\"text\":\"scan\"}"
        }) {
      assertNull(json, VoiceCommandListener.describe(json, null));
    }
  }

  private static VoiceCommand parseText(String text) {
    return VoiceCommand.parse("{\"text\" : \"" + text + "\"}");
  }

  /** A final result as Vosk prints it with setWords(true). */
  private static String withWords(String text, String word, String conf) {
    return "{\n  \"result\" : [{\n      \"conf\" : "
        + conf
        + ",\n      \"end\" : 1.2,\n      \"start\" : 0.6,\n      \"word\" : \""
        + word
        + "\"\n    }],\n  \"text\" : \""
        + text
        + "\"\n}";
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
