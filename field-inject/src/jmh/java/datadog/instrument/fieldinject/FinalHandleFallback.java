/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import java.lang.invoke.MethodHandle;
import java.util.function.Function;

/** Its fields and methods are copied into the generated final-handle dispatcher. */
final class FinalHandleFallback {
  private static final MethodHandle GET = DispatchBridge.target("get");
  private static final MethodHandle PUT = DispatchBridge.target("put");
  private static final MethodHandle GET_OR_PUT = DispatchBridge.target("getOrPut");
  private static final MethodHandle GET_OR_COMPUTE = DispatchBridge.target("getOrCompute");
  private static final MethodHandle REMOVE = DispatchBridge.target("remove");
  private static final MethodHandle CLEAN = DispatchBridge.target("removeStaleEntries");

  private FinalHandleFallback() {}

  public static Object get(Object key, int storeId) throws Throwable {
    return (Object) GET.invokeExact(key, storeId);
  }

  public static void put(Object key, int storeId, Object value) throws Throwable {
    PUT.invokeExact(key, storeId, value);
  }

  public static Object getOrPut(Object key, int storeId, Object value) throws Throwable {
    return (Object) GET_OR_PUT.invokeExact(key, storeId, value);
  }

  public static Object getOrCompute(Object key, int storeId, Function<Object, Object> factory)
      throws Throwable {
    return (Object) GET_OR_COMPUTE.invokeExact(key, storeId, factory);
  }

  public static Object remove(Object key, int storeId) throws Throwable {
    return (Object) REMOVE.invokeExact(key, storeId);
  }

  public static int removeStaleEntries() throws Throwable {
    return (int) CLEAN.invokeExact();
  }
}
