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

import de.schliweb.makeacopy.batch.BatchExitReport.Problem;
import org.junit.Test;

public class BatchExitReportTest {

  @Test
  public void countsEachProblemUntilItIsTaken() {
    BatchExitReport report = new BatchExitReport();
    report.add(Problem.TO_CHECK);
    report.add(Problem.TO_CHECK);
    report.add(Problem.PHOTO_KEPT);
    assertEquals(0, report.count(Problem.NOT_SCANNED));
    assertEquals(1, report.count(Problem.PHOTO_KEPT));
    assertEquals(2, report.take(Problem.TO_CHECK));
    assertEquals(0, report.take(Problem.TO_CHECK));
  }
}
