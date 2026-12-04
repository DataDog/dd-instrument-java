/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.util.function.Function;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Compares dispatch alternatives across key storage paths. Runs with the testing jar supplied
 * through -javaagent, including in each JMH fork.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(
    value = 3,
    jvmArgsAppend = {"-Xms512m", "-Xmx512m"})
@Threads(1)
public class ObjectStoreDispatchBenchmark {
  private static final int KEY_COUNT = 1024;
  private static final int KEY_MASK = KEY_COUNT - 1;
  private static final String KEY_TYPE = "benchmark.Dispatch.Key";
  private static final String VALUE_TYPE = "benchmark.Dispatch.Value";

  @Param({"direct", "finalHandle", "indy", "indyShared"})
  public String dispatch;

  @Param({"uninjected", "injected", "weakFallback"})
  public String storage;

  private final Object[] keys = new Object[KEY_COUNT];
  private final Object[] absentKeys = new Object[KEY_COUNT];
  private final Object value = new Object();
  private final Function<Object, Object> factory = key -> value;
  private ObjectStore<Object, Object> store;
  private int cursor;

  @Setup
  public void setup() throws Exception {
    String dispatchClass = DispatchBenchmarkSupport.install(dispatch);
    DispatchBenchmarkSupport.populateKeys(storage, dispatchClass, keys, absentKeys);
    store = ObjectStore.of(KEY_TYPE, VALUE_TYPE);
    for (int i = 0; i < KEY_COUNT; i++) {
      store.put(keys[i], value);
    }
    verifyDispatch();
  }

  private void verifyDispatch() throws Exception {
    verifyOperations(new Object());
    verifyOperations(absentKeys[0]);
    if (store.get(keys[0]) != value) {
      throw new AssertionError("Stored value missing: " + dispatch + "/" + storage);
    }
    int remaining = DispatchBenchmarkSupport.removeStaleEntries();
    if (!storage.equals("injected") && remaining < KEY_COUNT) {
      throw new AssertionError("Cleanup missed live entries: " + dispatch + "/" + storage);
    }
    int storeId = ObjectStoreIds.objectStoreId(KEY_TYPE, VALUE_TYPE);
    Object expectedGlobalValue =
        !dispatch.equals("direct") && !storage.equals("injected") ? value : null;
    if (GlobalObjectStore.get(keys[0], storeId) != expectedGlobalValue) {
      throw new AssertionError("Unexpected global storage: " + dispatch + "/" + storage);
    }
  }

  private void verifyOperations(Object key) {
    if (store.get(key) != null
        || store.getOrPut(key, value) != value
        || store.getOrCompute(key, factory) != value
        || store.remove(key) != value
        || store.getOrCompute(key, factory) != value
        || store.remove(key) != value) {
      throw new AssertionError("Dispatch operations failed: " + dispatch + "/" + storage);
    }
  }

  @Benchmark
  public Object getHit() {
    return store.get(keys[cursor++ & KEY_MASK]);
  }

  @Benchmark
  public Object getMiss() {
    return store.get(absentKeys[cursor++ & KEY_MASK]);
  }

  @Benchmark
  public void putExisting() {
    store.put(keys[cursor++ & KEY_MASK], value);
  }

  @Benchmark
  public Object putAndRemove() {
    Object key = absentKeys[cursor++ & KEY_MASK];
    store.put(key, value);
    return store.remove(key);
  }
}
