/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.data;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RegistryCleanerOrphanAgeTest {

  private static final long NOW = 1_800_000_000_000L;

  @Test
  public void pageBeingSavedIsKept() {
    assertTrue(RegistryCleaner.isTooRecent(NOW, NOW));
    assertTrue(RegistryCleaner.isTooRecent(NOW - 5_000L, NOW));
  }

  @Test
  public void oldDirectoryMayBeRemoved() {
    assertFalse(RegistryCleaner.isTooRecent(NOW - RegistryCleaner.ORPHAN_MIN_AGE_MS, NOW));
    assertFalse(RegistryCleaner.isTooRecent(0L, NOW));
  }

  @Test
  public void clockSetBackKeepsTheDirectory() {
    assertTrue(RegistryCleaner.isTooRecent(NOW + 3_600_000L, NOW));
  }
}
