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

import android.content.Context;
import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Saves preference files, empties them, and puts their former content back. */
public final class PrefsSnapshot {

  private final Context context;
  private final Map<String, Map<String, ?>> saved = new HashMap<>();

  private PrefsSnapshot(Context context) {
    this.context = context;
  }

  /** Snapshots and clears the given preference files, so that tests start from the defaults. */
  public static PrefsSnapshot takeAndClear(Context context, String... files) {
    PrefsSnapshot s = new PrefsSnapshot(context);
    for (String file : files) {
      SharedPreferences prefs = context.getSharedPreferences(file, Context.MODE_PRIVATE);
      s.saved.put(file, new HashMap<>(prefs.getAll()));
      prefs.edit().clear().commit();
    }
    return s;
  }

  @SuppressWarnings("unchecked")
  public void restore() {
    for (Map.Entry<String, Map<String, ?>> file : saved.entrySet()) {
      SharedPreferences.Editor editor =
          context.getSharedPreferences(file.getKey(), Context.MODE_PRIVATE).edit().clear();
      for (Map.Entry<String, ?> e : file.getValue().entrySet()) {
        Object v = e.getValue();
        if (v instanceof String s) editor.putString(e.getKey(), s);
        else if (v instanceof Boolean b) editor.putBoolean(e.getKey(), b);
        else if (v instanceof Integer i) editor.putInt(e.getKey(), i);
        else if (v instanceof Long l) editor.putLong(e.getKey(), l);
        else if (v instanceof Float f) editor.putFloat(e.getKey(), f);
        else if (v instanceof Set<?> set) editor.putStringSet(e.getKey(), (Set<String>) set);
      }
      editor.commit();
    }
  }
}
