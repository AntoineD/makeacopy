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

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** French voice commands of the batch scan mode. */
public enum VoiceCommand {
  SCAN("scan"),
  /** Appends a page to the open document ("suite" / "ajoute"). */
  SUITE("suite", "ajoute"),
  ANNULE("annule"),
  REFAIS("refais"),
  PAUSE("pause"),
  REPRENDS("reprends"),
  TERMINE("terminé");

  /** Vosk grammar (JSON array) restricting recognition to the commands. */
  public static final String GRAMMAR_JSON =
      Arrays.stream(values())
          .flatMap(c -> Arrays.stream(c.words))
          .map(w -> "\"" + w + "\"")
          .collect(Collectors.joining(",", "[", ",\"[unk]\"]"));

  /** Accent-free spoken word to command. */
  private static final Map<String, VoiceCommand> BY_WORD = new HashMap<>();

  static {
    for (VoiceCommand c : values()) {
      for (String w : c.words) BY_WORD.put(normalize(w), c);
    }
  }

  private static final Pattern TEXT_FIELD = Pattern.compile("\"text\"\\s*:\\s*\"([^\"]*)\"");

  /** Every word that triggers the command (all are in the grammar). */
  private final String[] words;

  VoiceCommand(String... words) {
    this.words = words;
  }

  /**
   * Parses a Vosk final result such as {@code {"text" : "scan"}}.
   *
   * @return the last known command contained in the text, or {@code null} if there is none
   */
  public static VoiceCommand parse(String voskResultJson) {
    if (voskResultJson == null) return null;
    Matcher m = TEXT_FIELD.matcher(voskResultJson);
    if (!m.find()) return null;
    String text = normalize(m.group(1));
    if (text.isEmpty()) return null;
    VoiceCommand found = null;
    for (String token : text.split("\\s+")) {
      VoiceCommand c = BY_WORD.get(token);
      if (c != null) found = c;
    }
    return found;
  }

  private static String normalize(String s) {
    String lower = s.trim().toLowerCase(Locale.ROOT);
    String decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD);
    return decomposed.replaceAll("\\p{M}+", "");
  }
}
