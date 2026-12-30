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

import java.io.File;

/** Package-private hooks of {@link BatchCaptureStore} for the tests of other packages. */
public final class CaptureStoreTestAccess {

  private CaptureStoreTestAccess() {}

  /** Makes a capture look left over by an earlier process. */
  public static void forgetLive(File photo) {
    BatchCaptureStore.forgetLive(photo);
  }
}
