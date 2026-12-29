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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.Test;

public class BatchSessionPagesTest {

  @Test
  public void protectReplacesPerOwnerAndReleaseForgets() {
    Object first = new Object();
    Object second = new Object();
    BatchSessionPages.protect(first, List.of("a", "b"));
    BatchSessionPages.protect(second, List.of("c"));
    assertEquals(Set.of("a", "b", "c"), BatchSessionPages.all());
    BatchSessionPages.protect(first, List.of("b"));
    assertEquals(Set.of("b", "c"), BatchSessionPages.all());
    BatchSessionPages.release(first);
    assertEquals(Set.of("c"), BatchSessionPages.all());
    BatchSessionPages.release(second);
    assertTrue(BatchSessionPages.all().isEmpty());
  }
}
