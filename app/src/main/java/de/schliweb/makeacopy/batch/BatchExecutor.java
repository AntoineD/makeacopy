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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The single processing thread of the voice batch scan mode, shared by every instance of the batch
 * screen. Serializing all batch work process-wide keeps the recovery journal and the exports
 * consistent when a new screen starts while the previous one still closes and exports its last
 * document. Never shut down: the tasks of a destroyed screen still run, in order.
 */
public final class BatchExecutor {

  private static ExecutorService instance;

  private BatchExecutor() {}

  /** The shared single-thread executor, created on first use. */
  public static synchronized ExecutorService get() {
    if (instance == null) {
      instance =
          Executors.newSingleThreadExecutor(
              r -> {
                Thread t = new Thread(r, "batch-scan");
                t.setDaemon(true);
                return t;
              });
    }
    return instance;
  }
}
