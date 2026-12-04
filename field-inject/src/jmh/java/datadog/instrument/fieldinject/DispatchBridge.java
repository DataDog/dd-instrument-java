/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collections;
import java.util.Map;

/** Bootstrap template for benchmark fallback linkage and direct-store cleanup. */
@SuppressWarnings("unused") // Called reflectively or from generated benchmark bytecode.
public final class DispatchBridge {
  private static Map<String, MethodHandle> targets = Collections.emptyMap();

  private DispatchBridge() {}

  /** Sweeps the relocated store used by the direct benchmark baseline. */
  public static int removeStaleEntries() {
    return GlobalObjectStore.removeStaleEntries();
  }

  public static void initialize(Map<String, MethodHandle> handles) {
    targets = handles;
  }

  public static MethodHandle target(String name) {
    MethodHandle target = targets.get(name);
    if (target == null) {
      throw new IllegalArgumentException(name);
    }
    return target;
  }

  public static CallSite bootstrap(MethodHandles.Lookup caller, String name, MethodType type) {
    return new ConstantCallSite(target(name).asType(type));
  }
}
