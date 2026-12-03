package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.initialize;
import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.newBootstrapDispatch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Exercises bootstrap glue initialization directly.
 *
 * <p>The expected initialization sequence is to initialize dispatch with a lookup scoped to the
 * {@code GlobalObjectStore} before making fallback calls. The failure tests deliberately bypass
 * this sequence to document the consequences of incomplete or incorrect setup. This makes the
 * ordering and lookup requirements explicit for code that integrates the glue.
 */
class BootstrapDispatchInitializationTest {
  @Test
  void initializeLinksEveryFallbackBeforeReturning() throws Exception {
    Class<?> dispatch = newBootstrapDispatch();
    initialize(dispatch);
    // Any fallback that still needs bootstrap will now fail, rather than silently linking lazily.
    dispatch.getField("globalLookup").set(null, null);

    Object key = new Object();
    for (Method method : dispatch.getDeclaredMethods()) {
      if (!Modifier.isPublic(method.getModifiers()) || method.getName().equals("initialize")) {
        continue;
      }
      Class<?>[] types = method.getParameterTypes();
      Object[] args = new Object[types.length];
      if (args.length > 0) {
        args[0] = key;
        args[1] = 0;
        if (args.length > 2 && types[2] == Function.class) {
          args[2] = (Function<Object, Object>) k -> null;
        }
      }
      method.invoke(null, args);
    }
  }

  @Test
  void firstLookupWins() throws Exception {
    Class<?> dispatch = newBootstrapDispatch();
    Method get = dispatch.getMethod("get", Object.class, int.class);
    Method put = dispatch.getMethod("put", Object.class, int.class, Object.class);
    Object key = new Object();
    int storeId = 123;
    GlobalObjectStore.put(key, storeId, "original");

    initialize(dispatch);
    initialize(dispatch, MethodHandles.lookup().in(OtherStore.class));

    assertThat(get.invoke(null, key, storeId)).isEqualTo("original");
    put.invoke(null, key, storeId, "updated");
    assertThat(GlobalObjectStore.get(key, storeId)).isEqualTo("updated");
    assertThat(get.invoke(null, key, storeId)).isEqualTo("updated");
  }

  @Test
  void callingGlueBeforeInitializationFails() throws Exception {
    Class<?> dispatch = newBootstrapDispatch();
    Method get = dispatch.getMethod("get", Object.class, int.class);
    Object key = new Object();
    int storeId = 124;

    assertThatThrownBy(() -> get.invoke(null, key, storeId))
        .isInstanceOf(InvocationTargetException.class)
        .hasCauseInstanceOf(BootstrapMethodError.class)
        .hasRootCauseInstanceOf(NullPointerException.class);
  }

  @Test
  void incorrectFirstLookupCannotBeReplaced() throws Exception {
    Class<?> dispatch = newBootstrapDispatch();
    // The lookup must be scoped to GlobalObjectStore, not merely originate in its package.
    assertThatThrownBy(() -> initialize(dispatch, MethodHandles.lookup()))
        .isInstanceOf(InvocationTargetException.class)
        .hasCauseInstanceOf(BootstrapMethodError.class)
        .cause()
        .cause()
        .isInstanceOf(NoSuchMethodException.class);
    assertThatThrownBy(() -> initialize(dispatch))
        .isInstanceOf(InvocationTargetException.class)
        .hasCauseInstanceOf(BootstrapMethodError.class);
  }

  @Test
  void cleanupReturnsBoundStoreResult() throws Exception {
    Class<?> dispatch = newBootstrapDispatch();
    initialize(dispatch, MethodHandles.lookup().in(OtherStore.class));

    assertThat(dispatch.getMethod("removeStaleEntries").invoke(null)).isEqualTo(42);
  }

  /** A valid alternate target that makes an unintended rebind observable. */
  public static class OtherStore {
    public static Object get(Object key, int storeId) {
      return "other store";
    }

    public static void put(Object key, int storeId, Object value) {}

    public static Object getOrPut(Object key, int storeId, Object value) {
      return "other store";
    }

    public static Object getOrCompute(Object key, int storeId, Function<?, ?> function) {
      return "other store";
    }

    public static Object remove(Object key, int storeId) {
      return "other store";
    }

    public static int removeStaleEntries() {
      return 42;
    }
  }
}
