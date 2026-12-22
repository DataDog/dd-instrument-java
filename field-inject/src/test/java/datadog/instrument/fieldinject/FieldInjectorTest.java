package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreTestKeys.fastPathKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import datadog.instrument.testing.TestAgent;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class FieldInjectorTest {

  private static final String BOOT_PREFIX = "java.lang.$Datadog$";
  private static final Object EXISTING_KEY = new Object();
  private static final Object EXISTING_VALUE = new Object();
  private static Library bootLibrary;
  private static Object bootStore;

  @BeforeAll
  static void enableFieldInjection() throws Exception {
    bootLibrary = new Library(true);
    Class<?> storeClass = bootLibrary.loadClass(ObjectStore.class.getName());
    bootStore = newStore(storeClass, "test.ExistingStore.Key", "test.ExistingStore.Value");
    storeClass
        .getMethod("put", Object.class, Object.class)
        .invoke(bootStore, EXISTING_KEY, EXISTING_VALUE);
    bootLibrary.enable();
    bootLibrary.removeTransformers();
  }

  @AfterAll
  static void closeBootLibrary() throws IOException {
    bootLibrary.close();
  }

  @TableTest({
    "name                 ",
    "'KeyWithValue'       ",
    "'ObjectStoreDispatch'"
  })
  void injectsObjectStoreGlueOnBootstrapClasspath(String name) throws Exception {
    assertThat(bootClass(name).getClassLoader()).isNull();
  }

  @TableTest({
    "name                              ",
    "'GlobalObjectStore$LookupKey'     ",
    "'GlobalObjectStore$LookupKeyCache'",
    "'GlobalObjectStore$StoreKey'      ",
    "'GlobalObjectStore$ValueComputer' ",
    "'GlobalObjectStore'               "
  })
  void globalStoreStaysOutOfBootstrapClasspath(String name) {
    assertThatThrownBy(() -> bootClass(name)).isInstanceOf(ClassNotFoundException.class);
  }

  @TableTest({
    "bootstrap",
    "false    ",
    "true     "
  })
  void oneArgumentOverloadLeavesFieldInjectionOff(boolean bootstrap) throws Exception {
    try (Library library = new Library(bootstrap)) {
      library.enable();
      // only the ObjectStore redirect: no field-inject transformer, no ClassLoader patch
      assertThat(library.transformers)
          .extracting(transformer -> transformer.getClass().getSimpleName())
          .contains("DispatchTransformer")
          .doesNotContain("FieldInjectTransformer", "DefineClassTransformer");
    }
  }

  @Test
  void bootstrapDispatchPreservesExistingValues() throws Exception {
    Class<?> storeClass = bootStore.getClass();
    assertThat(storeClass.getMethod("get", Object.class).invoke(bootStore, EXISTING_KEY))
        .isSameAs(EXISTING_VALUE);

    Class<?> globalStore = bootLibrary.loadClass(GlobalObjectStore.class.getName());
    Method globalGet = globalStore.getMethod("get", Object.class, int.class);
    Method globalPut = globalStore.getMethod("put", Object.class, int.class, Object.class);
    globalGet.setAccessible(true);
    globalPut.setAccessible(true);
    int storeId = storeId(bootStore);
    Object replacement = new Object();

    storeClass
        .getMethod("put", Object.class, Object.class)
        .invoke(bootStore, EXISTING_KEY, replacement);
    assertThat(globalGet.invoke(null, EXISTING_KEY, storeId)).isSameAs(replacement);

    globalPut.invoke(null, EXISTING_KEY, storeId, EXISTING_VALUE);
    assertThat(storeClass.getMethod("remove", Object.class).invoke(bootStore, EXISTING_KEY))
        .isSameAs(EXISTING_VALUE);
  }

  @Test
  void injectedDispatchCanStoreAndComputeValues() throws Exception {
    Class<?> dispatch = bootClass("ObjectStoreDispatch");
    Method get = dispatch.getMethod("get", Object.class, int.class);
    Method put = dispatch.getMethod("put", Object.class, int.class, Object.class);
    Method remove = dispatch.getMethod("remove", Object.class, int.class);
    Method getOrCompute =
        dispatch.getMethod("getOrCompute", Object.class, int.class, Function.class);
    Object key = new Object();
    Object value = new Object();
    int storeId = 1;

    assertThat(get.invoke(null, key, storeId)).isNull();
    put.invoke(null, key, storeId, value);
    assertThat(get.invoke(null, key, storeId)).isSameAs(value);
    assertThat(remove.invoke(null, key, storeId)).isSameAs(value);
    assertThat(get.invoke(null, key, storeId)).isNull();

    Function<Object, Object> compute = k -> value;
    assertThat(getOrCompute.invoke(null, key, storeId, compute)).isSameAs(value);
    assertThat(get.invoke(null, key, storeId)).isSameAs(value);
    remove.invoke(null, key, storeId);
  }

  @TableTest({
    "bootstrap | fastPath | preloaded",
    "true      | true     | true     ",
    "true      | true     | false    ",
    "true      | false    | true     ",
    "true      | false    | false    ",
    "false     | true     | true     ",
    "false     | true     | false    ",
    "false     | false    | true     ",
    "false     | false    | false    "
  })
  void objectStoreUsesSelectedDispatch(boolean bootstrap, boolean fastPath, boolean preloaded)
      throws Exception {
    try (Library library = new Library(bootstrap)) {
      String storeName = ObjectStore.class.getName();
      if (!preloaded) {
        library.enable();
      }
      Class<?> storeClass = library.loadClass(storeName);
      Object store = newStore(storeClass, "test.FieldInjector.Key", "test.FieldInjector.Value");
      library.enable();
      // Dispatch must survive later retransformation.
      library.instrumentation.retransformClasses(storeClass);

      String prefix = bootstrap ? BOOT_PREFIX : "datadog.instrument.fieldinject.";
      Class<?> dispatch = library.loadClass(prefix + "ObjectStoreDispatch");
      Map<Integer, Object> values = new HashMap<>();
      Object key =
          fastPath ? fastPathKey(library.loadClass(prefix + "KeyWithValue"), values) : new Object();
      int storeId = storeId(store);
      Method get = storeClass.getMethod("get", Object.class);
      Method put = storeClass.getMethod("put", Object.class, Object.class);
      Method getOrPut = storeClass.getMethod("getOrPut", Object.class, Object.class);
      Method getOrCompute = storeClass.getMethod("getOrCompute", Object.class, Function.class);
      Method remove = storeClass.getMethod("remove", Object.class);
      Object value = new Object();

      assertThat(get.invoke(store, key)).isNull();
      put.invoke(store, key, value);
      assertThat(get.invoke(store, key)).isSameAs(value);
      if (fastPath) {
        assertThat(values).containsEntry(storeId, value);
      } else {
        assertThat(
                dispatch.getMethod("weakGet", Object.class, int.class).invoke(null, key, storeId))
            .isSameAs(value);
        // Cleanup stays local even when bootstrap dispatch uses the first library's store.
        assertThat((Integer) storeClass.getMethod("removeStaleEntries").invoke(null))
            .isNotNegative();
      }
      assertThat(getOrPut.invoke(store, key, new Object())).isSameAs(value);
      assertThat(remove.invoke(store, key)).isSameAs(value);
      assertThat(get.invoke(store, key)).isNull();
      assertThat(getOrPut.invoke(store, key, value)).isSameAs(value);
      assertThat(remove.invoke(store, key)).isSameAs(value);
      Function<Object, Object> compute = k -> value;
      assertThat(getOrCompute.invoke(store, key, compute)).isSameAs(value);

      int registrations = library.transformers.size();
      library.enable();
      assertThat(library.transformers).hasSize(registrations);
      assertThat(get.invoke(store, key)).isSameAs(value);
      assertThat(remove.invoke(store, key)).isSameAs(value);
      assertThat(values).isEmpty();
    }
  }

  @TableTest({
    "failurePoint        ",
    "'addTransformer'    ",
    "'retransformClasses'"
  })
  void failedEnablementPreservesGlobalStore(String failurePoint) throws Exception {
    try (Library library = new Library(false)) {
      Class<?> storeClass = library.loadClass(ObjectStore.class.getName());
      Object store =
          newStore(storeClass, "test.FailedEnablement.Key", "test.FailedEnablement.Value");
      Method get = storeClass.getMethod("get", Object.class);
      Method put = storeClass.getMethod("put", Object.class, Object.class);
      Method remove = storeClass.getMethod("remove", Object.class);
      Object key = new Object();
      Object value = new Object();
      put.invoke(store, key, value);
      Instrumentation refusingDispatch =
          (Instrumentation)
              Proxy.newProxyInstance(
                  getClass().getClassLoader(),
                  new Class<?>[] {Instrumentation.class},
                  (proxy, method, args) -> {
                    if (method.getName().equals(failurePoint)) {
                      throw new UnsupportedOperationException("Dispatch refused");
                    }
                    try {
                      return method.invoke(library.instrumentation, args);
                    } catch (InvocationTargetException e) {
                      throw e.getCause();
                    }
                  });

      library.enable(refusingDispatch);

      assertThat(get.invoke(store, key)).isSameAs(value);
      for (ClassFileTransformer transformer : library.transformers) {
        assertThat(TestAgent.getInstrumentation().removeTransformer(transformer)).isFalse();
      }
      library.enable();
      assertThat(remove.invoke(store, key)).isSameAs(value);

      Map<Integer, Object> values = new HashMap<>();
      Object fieldKey =
          fastPathKey(library.loadClass("datadog.instrument.fieldinject.KeyWithValue"), values);
      put.invoke(store, fieldKey, value);
      assertThat(values).hasSize(1).containsValue(value);
      assertThat(get.invoke(store, fieldKey)).isSameAs(value);
      assertThat(remove.invoke(store, fieldKey)).isSameAs(value);
      assertThat(values).isEmpty();
    }
  }

  @Test
  void failedRetransformationOfInitiallyUnloadedStorePreservesGlobalStore() throws Exception {
    try (Library library = new Library(true)) {
      String storeName = ObjectStore.class.getName();
      Instrumentation refusingRetransformation =
          (Instrumentation)
              Proxy.newProxyInstance(
                  getClass().getClassLoader(),
                  new Class<?>[] {Instrumentation.class},
                  (proxy, method, args) -> {
                    if (method.getName().equals("retransformClasses")
                        && ((Class<?>[]) args[0])[0].getName().equals(storeName)) {
                      throw new UnsupportedOperationException("Retransformation refused");
                    }
                    try {
                      return method.invoke(library.instrumentation, args);
                    } catch (InvocationTargetException e) {
                      throw e.getCause();
                    }
                  });

      library.enable(refusingRetransformation);

      Class<?> storeClass = library.loadClass(storeName);
      Object store = newStore(storeClass, "test.UnloadedStore.Key", "test.UnloadedStore.Value");
      Object key = new Object();
      Object value = new Object();
      storeClass.getMethod("put", Object.class, Object.class).invoke(store, key, value);

      TestAgent.getInstrumentation().retransformClasses(storeClass);

      assertThat(storeClass.getMethod("get", Object.class).invoke(store, key)).isSameAs(value);
      storeClass.getMethod("remove", Object.class).invoke(store, key);
    }
  }

  private static Class<?> bootClass(String name) throws ClassNotFoundException {
    return Class.forName(BOOT_PREFIX + name, false, null);
  }

  private static Object newStore(Class<?> storeClass, String keyType, String valueType)
      throws ReflectiveOperationException {
    return storeClass.getMethod("of", String.class, String.class).invoke(null, keyType, valueType);
  }

  private static int storeId(Object store) throws ReflectiveOperationException {
    Field id = store.getClass().getDeclaredField("storeId");
    id.setAccessible(true);
    return id.getInt(store);
  }

  /** Prevents changes to ObjectStore in other tests. */
  private static final class Library implements Closeable {
    private final URLClassLoader loader;
    final List<ClassFileTransformer> transformers = new ArrayList<>();
    final Instrumentation instrumentation;

    Library(boolean bootstrap) throws Exception {
      String[] classpath = System.getProperty("java.class.path").split(File.pathSeparator);
      URL[] urls = new URL[classpath.length];
      for (int i = 0; i < classpath.length; i++) {
        urls[i] = new File(classpath[i]).toURI().toURL();
      }
      loader = URLClassLoader.newInstance(urls, null);
      Instrumentation inst = TestAgent.getInstrumentation();
      instrumentation =
          (Instrumentation)
              Proxy.newProxyInstance(
                  FieldInjectorTest.class.getClassLoader(),
                  new Class<?>[] {Instrumentation.class},
                  (proxy, method, args) -> {
                    if (!bootstrap
                        && (method.getName().equals("redefineModule")
                            || (method.getName().equals("retransformClasses")
                                && ((Class<?>[]) args[0])[0].getClassLoader() == null))) {
                      throw new UnsupportedOperationException("Bootstrap injection refused");
                    }
                    try {
                      Object result = method.invoke(inst, args);
                      if (method.getName().equals("addTransformer")) {
                        transformers.add((ClassFileTransformer) args[0]);
                      }
                      return result;
                    } catch (InvocationTargetException e) {
                      throw e.getCause();
                    }
                  });
    }

    void enable() throws Exception {
      enable(instrumentation);
    }

    void enable(Instrumentation inst) throws Exception {
      loadClass(FieldInjector.class.getName())
          .getMethod("enableFieldInjection", Instrumentation.class)
          .invoke(null, inst);
    }

    Class<?> loadClass(String name) throws ClassNotFoundException {
      return loader.loadClass(name);
    }

    @Override
    public void close() throws IOException {
      removeTransformers();
      loader.close();
    }

    void removeTransformers() {
      for (ClassFileTransformer transformer : transformers) {
        TestAgent.getInstrumentation().removeTransformer(transformer);
      }
      transformers.clear();
    }
  }
}
