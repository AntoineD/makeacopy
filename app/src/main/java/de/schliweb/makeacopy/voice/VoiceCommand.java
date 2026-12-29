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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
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

  // Measured on the phone: commands said alone scored 1.00, false ones mostly below 0.90
  private static final double MIN_CONFIDENCE = 0.90;

  /** Every word that triggers the command (all are in the grammar). */
  private final String[] words;

  VoiceCommand(String... words) {
    this.words = words;
  }

  /**
   * Parses a Vosk final result such as {@code {"text" : "scan"}}. A command counts only when said
   * alone: the restricted grammar forces speech that is not meant for the app onto its words, so a
   * command word among other words is likely a false one. So is a word with a low {@code conf} in
   * the {@code result} array; a result without scores is not filtered.
   *
   * @return the command if the text is exactly one command word with enough confidence, or {@code
   *     null}
   */
  public static VoiceCommand parse(String voskResultJson) {
    try {
      JsonObject root = JsonParser.parseString(voskResultJson).getAsJsonObject();
      // No key is empty or has a space
      VoiceCommand command = BY_WORD.get(normalize(root.get("text").getAsString()));
      if (command == null || !root.has("result")) return command;
      for (JsonElement word : root.getAsJsonArray("result")) {
        JsonElement conf = word.getAsJsonObject().get("conf");
        if (conf != null && conf.getAsDouble() < MIN_CONFIDENCE) return null;
      }
      return command;
    } catch (RuntimeException e) { // null or malformed JSON
      return null;
    }
  }

  private static String normalize(String s) {
    String lower = s.trim().toLowerCase(Locale.ROOT);
    String decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD);
    return decomposed.replaceAll("\\p{M}+", "");
  }
}
