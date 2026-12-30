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

/**
 * Counts the pages with a problem that were processed after the batch screen was left, when nothing
 * else tells the user. Pure Java, not thread-safe.
 */
public final class BatchExitReport {

  public enum Problem {
    NOT_SCANNED,
    /** Failed for now: the photo is processed again at the next start. */
    PHOTO_KEPT,
    /** Saved, but blurry, cropped by guess or without text. */
    TO_CHECK
  }

  private final int[] counts = new int[Problem.values().length];

  public void add(Problem problem) {
    counts[problem.ordinal()]++;
  }

  public int count(Problem problem) {
    return counts[problem.ordinal()];
  }

  /** Returns the count and starts it again at zero. */
  public int take(Problem problem) {
    int n = count(problem);
    counts[problem.ordinal()] = 0;
    return n;
  }
}
