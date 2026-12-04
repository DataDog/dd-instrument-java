package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreIds.objectStoreId;
import static datadog.instrument.fieldinject.ObjectStoreTestKeys.fastPathKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

/**
 * Loads and actually invokes the generated {@code ObjectStoreDispatch} bytecode, to check its
 * fast-path/fallback dispatch and double-checked locking behave correctly - not just that the
 * bytecode passes structural verification (see {@code ObjectStoreGlueGeneratorTest}).
 *
 * <p>This suite uses local dispatch. {@link BootstrapDispatchTest} repeats it with the bootstrap
 * glue linked to the same {@link GlobalObjectStore}.
 */
class LocalDispatchTest {

  private Class<?> keyWithValueClass;
  private Method getMethod;
  private Method putMethod;
  private Method getOrPutMethod;
  private Method getOrComputeMethod;
  private Method removeMethod;
  private Method weakGetMethod;
  private Method weakPutMethod;

  @BeforeEach
  void loadGeneratedClasses() throws Exception {
    loadGeneratedClasses(
        Class.forName("datadog.instrument.fieldinject.KeyWithValue"),
        Class.forName("datadog.instrument.fieldinject.ObjectStoreDispatch"));
  }

  final void loadGeneratedClasses(Class<?> keyClass, Class<?> dispatchClass) throws Exception {
    keyWithValueClass = keyClass;

    getMethod = dispatchClass.getMethod("get", Object.class, int.class);
    putMethod = dispatchClass.getMethod("put", Object.class, int.class, Object.class);
    getOrPutMethod = dispatchClass.getMethod("getOrPut", Object.class, int.class, Object.class);
    getOrComputeMethod =
        dispatchClass.getMethod("getOrCompute", Object.class, int.class, Function.class);
    removeMethod = dispatchClass.getMethod("remove", Object.class, int.class);
    weakGetMethod = dispatchClass.getMethod("weakGet", Object.class, int.class);
    weakPutMethod = dispatchClass.getMethod("weakPut", Object.class, int.class, Object.class);
  }

  @Test
  void fastPathRoundTripsThroughAccessorAndBypassesGlobalStore() throws Exception {
    int storeId = objectStoreId("test.Dispatch.FastPath.Key", "test.Dispatch.FastPath.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    Object key = fastPathKey(keyWithValueClass, backing);

    // seed the global store, so we can tell if the fast path ever reads from or writes to it
    GlobalObjectStore.put(key, storeId, "global");

    assertThat(getMethod.invoke(null, key, storeId))
        .as("fast path get must not fall back to the global store")
        .isNull();

    putMethod.invoke(null, key, storeId, "value");

    assertThat(backing.get(storeId)).isEqualTo("value");
    assertThat(getMethod.invoke(null, key, storeId)).isEqualTo("value");
    assertThat(GlobalObjectStore.get(key, storeId))
        .as("fast path put must not write to the global store")
        .isEqualTo("global");
  }

  @Test
  void uninjectedKeysUseGlobalStore() throws Exception {
    int storeId = objectStoreId("test.Dispatch.Fallback.Key", "test.Dispatch.Fallback.Value");
    Object key = new Object();

    putMethod.invoke(null, key, storeId, "value");

    assertThat(GlobalObjectStore.get(key, storeId)).isEqualTo("value");
    assertThat(getMethod.invoke(null, key, storeId)).isEqualTo("value");
    GlobalObjectStore.put(key, storeId, "updated globally");
    assertThat(getMethod.invoke(null, key, storeId)).isEqualTo("updated globally");
    putMethod.invoke(null, key, storeId, "value");
    assertThat(getOrPutMethod.invoke(null, key, storeId, "ignored")).isEqualTo("value");
    assertThat(removeMethod.invoke(null, key, storeId)).isEqualTo("value");
    assertThat(GlobalObjectStore.get(key, storeId)).isNull();

    assertThat(getOrPutMethod.invoke(null, key, storeId, "put-if-absent"))
        .isEqualTo("put-if-absent");
    assertThat(GlobalObjectStore.get(key, storeId)).isEqualTo("put-if-absent");
    assertThat(removeMethod.invoke(null, key, storeId)).isEqualTo("put-if-absent");

    AtomicInteger computeCalls = new AtomicInteger();
    Function<Object, Object> compute =
        k -> {
          computeCalls.incrementAndGet();
          return "computed";
        };
    assertThat(getOrComputeMethod.invoke(null, key, storeId, compute)).isEqualTo("computed");
    assertThat(getOrComputeMethod.invoke(null, key, storeId, compute)).isEqualTo("computed");
    assertThat(computeCalls).hasValue(1);
    assertThat(GlobalObjectStore.get(key, storeId)).isEqualTo("computed");
  }

  @Test
  void getOrPutOnlySetsAccessorWhenAbsent() throws Exception {
    int storeId = objectStoreId("test.Dispatch.GetOrPut.Key", "test.Dispatch.GetOrPut.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    Object key = fastPathKey(keyWithValueClass, backing);

    assertThat(getOrPutMethod.invoke(null, key, storeId, "first")).isEqualTo("first");
    assertThat(backing.get(storeId)).isEqualTo("first");

    assertThat(getOrPutMethod.invoke(null, key, storeId, "second")).isEqualTo("first");
    assertThat(backing.get(storeId))
        .as("existing accessor value must not be overwritten")
        .isEqualTo("first");
  }

  @Test
  void getOrComputeInvokesFunctionWithOriginalKeyOnlyWhenAbsent() throws Exception {
    int storeId =
        objectStoreId("test.Dispatch.GetOrCompute.Key", "test.Dispatch.GetOrCompute.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    Object key = fastPathKey(keyWithValueClass, backing);
    AtomicReference<Object> receivedKey = new AtomicReference<>();

    Function<Object, Object> computeOnce =
        k -> {
          receivedKey.set(k);
          return "computed";
        };
    assertThat(getOrComputeMethod.invoke(null, key, storeId, computeOnce)).isEqualTo("computed");
    assertThat(receivedKey.get())
        .as("function should receive the original key, not the accessor")
        .isSameAs(key);
    assertThat(backing.get(storeId)).isEqualTo("computed");

    AtomicBoolean called = new AtomicBoolean(false);
    Function<Object, Object> shouldNotRun =
        k -> {
          called.set(true);
          return "should-not-be-used";
        };
    assertThat(getOrComputeMethod.invoke(null, key, storeId, shouldNotRun)).isEqualTo("computed");
    assertThat(called).as("compute function must not run when a value already exists").isFalse();
  }

  @Test
  void removeReturnsPreviousValueAndClearsAccessor() throws Exception {
    int storeId = objectStoreId("test.Dispatch.Remove.Key", "test.Dispatch.Remove.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    Object key = fastPathKey(keyWithValueClass, backing);
    backing.put(storeId, "existing");

    assertThat(removeMethod.invoke(null, key, storeId)).isEqualTo("existing");
    assertThat(backing.get(storeId)).isNull();
  }

  @Test
  void removeDoesNotWriteToAccessorWhenValueIsAbsent() throws Exception {
    int storeId =
        objectStoreId("test.Dispatch.RemoveAbsent.Key", "test.Dispatch.RemoveAbsent.Value");
    AtomicInteger setterCalls = new AtomicInteger();
    InvocationHandler handler =
        (proxy, method, args) -> {
          if (args.length == 1) {
            return null;
          }
          setterCalls.incrementAndGet();
          return null;
        };
    Object key =
        Proxy.newProxyInstance(
            keyWithValueClass.getClassLoader(), new Class<?>[] {keyWithValueClass}, handler);

    assertThat(removeMethod.invoke(null, key, storeId)).isNull();
    assertThat(setterCalls).hasValue(0);
  }

  @Test
  void missingInjectedStoreUsesWeakFallback() throws Exception {
    int injectedId = objectStoreId("test.Dispatch.Weak.Key", "test.Dispatch.Weak.Injected");
    int fallbackId = objectStoreId("test.Dispatch.Weak.Key", "test.Dispatch.Weak.Fallback");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    Object key = injectedKey(backing, Collections.singleton(injectedId));

    putMethod.invoke(null, key, fallbackId, "fallback");
    assertThat(getMethod.invoke(null, key, fallbackId)).isEqualTo("fallback");
    assertThat(GlobalObjectStore.get(key, fallbackId)).isEqualTo("fallback");

    assertThat(getOrPutMethod.invoke(null, key, fallbackId, "ignored")).isEqualTo("fallback");
    assertThat(removeMethod.invoke(null, key, fallbackId)).isEqualTo("fallback");
    assertThat(GlobalObjectStore.get(key, fallbackId))
        .as("remove must clear the global store via weakPut")
        .isNull();
    assertThat(
            getOrComputeMethod.invoke(
                null, key, fallbackId, (Function<Object, Object>) k -> "computed"))
        .isEqualTo("computed");
    assertThat(GlobalObjectStore.get(key, fallbackId)).isEqualTo("computed");

    // stores the accessor does have should still use the injected field
    putMethod.invoke(null, key, injectedId, "injected");
    assertThat(backing).containsOnlyKeys(injectedId);
    assertThat(GlobalObjectStore.get(key, injectedId)).isNull();
  }

  @TableTest({
    "operation     ",
    "'getOrPut'    ",
    "'getOrCompute'"
  })
  void concurrentInsertionOnSameKeyConvergesToASingleWinner(String operation) throws Exception {
    int storeId = objectStoreId("test.Dispatch.Concurrent.Key", "test.Dispatch.Concurrent.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    int threadCount = 8;
    CountDownLatch initialReads = new CountDownLatch(threadCount);
    AtomicInteger getterCalls = new AtomicInteger();
    AtomicInteger setterCalls = new AtomicInteger();
    AtomicInteger computeCalls = new AtomicInteger();
    InvocationHandler handler =
        (proxy, method, args) -> {
          if (args.length == 1) {
            if (getterCalls.incrementAndGet() <= threadCount) {
              initialReads.countDown();
              if (!initialReads.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("not every contender reached the initial accessor read");
              }
              // Every caller must take the initial miss, even if another has since stored a value.
              return null;
            }
            return backing.get((Integer) args[0]);
          }
          setterCalls.incrementAndGet();
          backing.put((Integer) args[0], args[1]);
          return null;
        };
    Object key =
        Proxy.newProxyInstance(
            keyWithValueClass.getClassLoader(), new Class<?>[] {keyWithValueClass}, handler);

    ExecutorService executor = Executors.newFixedThreadPool(threadCount);
    List<Object> results = new ArrayList<>();
    try {
      List<java.util.concurrent.Future<Object>> futures = new ArrayList<>();
      for (int t = 0; t < threadCount; t++) {
        String candidate = "candidate-" + t;
        futures.add(
            executor.submit(
                () -> {
                  if (operation.equals("getOrPut")) {
                    return getOrPutMethod.invoke(null, key, storeId, candidate);
                  }
                  return getOrComputeMethod.invoke(
                      null,
                      key,
                      storeId,
                      (Function<Object, Object>)
                          k -> {
                            assertThat(k).isSameAs(key);
                            computeCalls.incrementAndGet();
                            return candidate;
                          });
                }));
      }
      for (java.util.concurrent.Future<Object> future : futures) {
        results.add(future.get(10, TimeUnit.SECONDS));
      }
    } finally {
      executor.shutdownNow();
    }

    assertThat(computeCalls).hasValue(operation.equals("getOrCompute") ? 1 : 0);
    Object winner = backing.get(storeId);
    assertThat(setterCalls)
        .as("only the first contender inside the lock should set the value")
        .hasValue(1);
    assertThat(results)
        .as("double-checked locking should make every caller see the same winning value")
        .allMatch(winner::equals);
  }

  @Test
  void concurrentRemovalHasSingleWinner() throws Exception {
    int storeId =
        objectStoreId("test.Dispatch.ConcurrentRemove.Key", "test.Dispatch.ConcurrentRemove.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    backing.put(storeId, "existing");
    CountDownLatch initialReads = new CountDownLatch(2);
    AtomicInteger getterCalls = new AtomicInteger();
    AtomicInteger setterCalls = new AtomicInteger();
    Object key =
        Proxy.newProxyInstance(
            keyWithValueClass.getClassLoader(),
            new Class<?>[] {keyWithValueClass},
            (proxy, method, args) -> {
              if (args.length == 1) {
                if (getterCalls.incrementAndGet() <= 2) {
                  initialReads.countDown();
                  if (!initialReads.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("both removers must reach the initial accessor read");
                  }
                  // Both callers must observe the value before either can remove it.
                  return "existing";
                }
                return backing.get((Integer) args[0]);
              }
              setterCalls.incrementAndGet();
              backing.put((Integer) args[0], args[1]);
              return null;
            });

    ExecutorService executor =
        Executors.newFixedThreadPool(
            2,
            r -> {
              Thread thread = new Thread(r, "dispatch-remove");
              thread.setDaemon(true);
              return thread;
            });
    List<Object> results = new ArrayList<>();
    try {
      java.util.concurrent.Future<Object> first =
          executor.submit(() -> removeMethod.invoke(null, key, storeId));
      java.util.concurrent.Future<Object> second =
          executor.submit(() -> removeMethod.invoke(null, key, storeId));
      results.add(first.get(10, TimeUnit.SECONDS));
      results.add(second.get(10, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }

    assertThat(results).containsExactlyInAnyOrder("existing", null);
    assertThat(setterCalls).hasValue(1);
    assertThat(backing.get(storeId)).isNull();
  }

  @TableTest({
    "failurePoint",
    "'compute'   ",
    "'get'       ",
    "'put'       "
  })
  void failureInsideMonitorReleasesLockAndAllowsRetry(String failurePoint) throws Exception {
    int storeId = objectStoreId("test.Dispatch.Failure.Key", "test.Dispatch.Failure.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    RuntimeException failure = new IllegalStateException("expected failure");
    AtomicBoolean failOnce = new AtomicBoolean(true);
    Object key =
        Proxy.newProxyInstance(
            keyWithValueClass.getClassLoader(),
            new Class<?>[] {keyWithValueClass},
            (proxy, method, args) -> {
              boolean getter = args.length == 1;
              if (Thread.holdsLock(proxy)
                  && failurePoint.equals(getter ? "get" : "put")
                  && failOnce.getAndSet(false)) {
                throw failure;
              }
              if (getter) {
                return backing.get((Integer) args[0]);
              }
              backing.put((Integer) args[0], args[1]);
              return null;
            });
    Function<Object, Object> compute =
        k -> {
          if (failurePoint.equals("compute") && failOnce.getAndSet(false)) {
            throw failure;
          }
          return "computed";
        };

    assertThatThrownBy(() -> getOrComputeMethod.invoke(null, key, storeId, compute))
        .isInstanceOf(InvocationTargetException.class)
        .hasCause(failure);
    assertThat(backing).isEmpty();

    // Retry on a different thread so a reentrant acquisition cannot hide a leaked monitor.
    ExecutorService executor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread thread = new Thread(r, "dispatch-retry");
              // A broken monitor exit must not prevent the test JVM from stopping.
              thread.setDaemon(true);
              return thread;
            });
    try {
      assertThat(
              executor
                  .submit(() -> getOrComputeMethod.invoke(null, key, storeId, compute))
                  .get(10, TimeUnit.SECONDS))
          .isEqualTo("computed");
    } finally {
      executor.shutdownNow();
    }
    assertThat(backing.get(storeId)).isEqualTo("computed");
  }

  @Test
  void nullComputedValueIsNotCachedAndCanBeRetried() throws Exception {
    int storeId = objectStoreId("test.Dispatch.NullCompute.Key", "test.Dispatch.NullCompute.Value");
    Map<Integer, Object> backing = Collections.synchronizedMap(new HashMap<>());
    Object key = fastPathKey(keyWithValueClass, backing);
    AtomicInteger calls = new AtomicInteger();
    Function<Object, Object> compute = k -> calls.incrementAndGet() <= 2 ? null : "computed";

    assertThat(getOrComputeMethod.invoke(null, key, storeId, compute)).isNull();
    assertThat(getMethod.invoke(null, key, storeId)).isNull();
    assertThat(getOrComputeMethod.invoke(null, key, storeId, compute)).isNull();
    assertThat(getOrComputeMethod.invoke(null, key, storeId, compute)).isEqualTo("computed");
    assertThat(getOrComputeMethod.invoke(null, key, storeId, compute)).isEqualTo("computed");
    assertThat(calls).hasValue(3);
    assertThat(backing.get(storeId)).isEqualTo("computed");
  }

  @Test
  void removeStaleEntriesReportsSizeAndReleasesValuesForCollectedKeys() throws Exception {
    int storeId = objectStoreId("test.Dispatch.Cleanup.Key", "test.Dispatch.Cleanup.Value");
    Object liveKey = new Object();
    putMethod.invoke(null, liveKey, storeId, "alive");
    WeakReference<Object> staleValue = putWithEphemeralKey(storeId);
    assertThat(staleValue.get()).isNotNull();

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    int remaining;
    WeakReference<Object> gcProbe;
    do {
      remaining = ObjectStore.removeStaleEntries();
      // An independent probe distinguishes unavailable GC from a value retained by broken cleanup.
      gcProbe = new WeakReference<>(new Object());
      System.gc();
      if (staleValue.get() == null) {
        break;
      }
      Thread.sleep(10);
    } while (System.nanoTime() < deadline);

    assertThat(remaining).as("the live entry must be included in the size").isPositive();
    assertThat(getMethod.invoke(null, liveKey, storeId)).isEqualTo("alive");
    removeMethod.invoke(null, liveKey, storeId);
    assumeTrue(
        staleValue.get() == null || gcProbe.get() == null,
        "GC did not collect the independent probe within the timeout");
    assertThat(staleValue.get()).as("cleanup must release the stale entry's value").isNull();
  }

  private WeakReference<Object> putWithEphemeralKey(int storeId) throws Exception {
    Object key = new Object();
    Object value = new Object();
    putMethod.invoke(null, key, storeId, value);
    return new WeakReference<>(value);
  }

  /**
   * Mimics a field-injected key: stores it has fields for use the backing map, anything else falls
   * back via {@code ObjectStoreDispatch.weakGet/weakPut} (injected code can't assume it has access
   * to {@code GlobalObjectStore}). Fails fast if the accessor is re-entered by a recursive
   * fallback.
   */
  private Object injectedKey(Map<Integer, Object> backing, Set<Integer> injectedIds) {
    AtomicInteger depth = new AtomicInteger();
    InvocationHandler handler =
        (proxy, method, args) -> {
          if (depth.incrementAndGet() > 1) {
            // fail fast, rather than recursing until the stack overflows
            throw new AssertionError("weakGet/weakPut must not re-enter the accessor");
          }
          try {
            Integer storeId = (Integer) args[0];
            if (args.length == 1) {
              return injectedIds.contains(storeId)
                  ? backing.get(storeId)
                  : weakGetMethod.invoke(null, proxy, storeId);
            }
            if (injectedIds.contains(storeId)) {
              backing.put(storeId, args[1]);
            } else {
              weakPutMethod.invoke(null, proxy, storeId, args[1]);
            }
            return null;
          } finally {
            depth.decrementAndGet();
          }
        };
    return Proxy.newProxyInstance(
        keyWithValueClass.getClassLoader(), new Class<?>[] {keyWithValueClass}, handler);
  }
}
