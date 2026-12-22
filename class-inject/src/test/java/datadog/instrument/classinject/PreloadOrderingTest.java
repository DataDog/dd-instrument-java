package datadog.instrument.classinject;

import static datadog.instrument.classinject.HierarchyFixtures.type;
import static org.assertj.core.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassFileTransformer;
import java.lang.ref.WeakReference;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PreloadOrderingTest {
  @BeforeAll
  static void enable() {
    PreloadTestSupport.enable();
  }

  @BeforeEach
  @AfterEach
  void reset() {
    RecordingListener.INSTANCE.reset();
  }

  @Test
  void parentsTransformBeforeChildrenInShuffledOrder() throws Exception {
    Map<String, byte[]> family = HierarchyFixtures.family("ordering");
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(family);
    OrderRecordingTransformer observer = new OrderRecordingTransformer(loader);
    TestAgent.getInstrumentation().addTransformer(observer);
    try {
      loadShuffled(family, loader, 42);
      assertOrdered(family.keySet(), observer.order);
    } finally {
      TestAgent.getInstrumentation().removeTransformer(observer);
    }
  }

  @Test
  void contextIsHandedToTransformer() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put("context/Parent", type("context/Parent", ACC_PUBLIC, "java/lang/Object"));
    classes.put(
        "context/I",
        type("context/I", ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE, "java/lang/Object"));
    classes.put("context/Child", type("context/Child", ACC_PUBLIC, "context/Parent", "context/I"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    Object payload = new Object();
    RecordingListener.INSTANCE.behavior((l, a, n, s, i) -> payload);
    Map<String, ClassDefinitionContext> contexts = new HashMap<>();
    ClassFileTransformer observer =
        capture(
            loader, (name, bytes) -> contexts.put(name, ClassDefinitionContext.take(loader, name)));
    TestAgent.getInstrumentation().addTransformer(observer);
    try {
      Class<?> child = loader.loadClass("context.Child");
      ClassDefinitionContext context = contexts.get("context/Child");
      assertThat(context).isNotNull();
      assertThat(context.complete()).isTrue();
      assertThat(context.payload()).isSameAs(payload);
      assertThat(context.superName()).isEqualTo("context/Parent");
      assertThat(context.interfaces()).containsExactly("context/I");
      RecordingListener.Record record =
          RecordingListener.INSTANCE.records(loader).stream()
              .filter(r -> r.name.equals("context/Child"))
              .findFirst()
              .get();
      assertThat(record.parent).isSameAs(child.getSuperclass());
      assertThat(record.interfaces).containsExactly(child.getInterfaces());
    } finally {
      TestAgent.getInstrumentation().removeTransformer(observer);
    }
  }

  @Test
  void byteArrayOffsetsAreHonoured() {
    byte[] bytes = type("offsets/Child", ACC_PUBLIC, "java/lang/Object");
    byte[] padded = new byte[bytes.length + 12];
    System.arraycopy(bytes, 0, padded, 7, bytes.length);
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    loader.define(padded, 7, bytes.length);
    assertThat(RecordingListener.INSTANCE.records(loader))
        .extracting(r -> r.name)
        .containsExactly("offsets/Child");
  }

  @Test
  void missingSuperclassFailsLikeWithoutAgent() throws Exception {
    onFreshThread(
        () -> {
          byte[] bytes = type("missing/Child", ACC_PUBLIC, "missing/Parent");
          HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
          List<String> transformed = new ArrayList<>();
          ClassFileTransformer observer =
              capture(
                  loader,
                  (name, bytecode) -> transformed.add(ClassFile.header(bytecode).className));
          TestAgent.getInstrumentation().addTransformer(observer);
          try {
            assertThatThrownBy(() -> loader.define(bytes, 0, bytes.length))
                .isInstanceOf(NoClassDefFoundError.class)
                .hasMessageContaining("missing/Parent");
            assertThat(transformed).containsExactly("missing/Child");
            assertThat(RecordingListener.INSTANCE.records(loader)).isEmpty();
            assertThat(ClassDefinitionContext.take(loader, "missing/Child").complete()).isFalse();
            byte[] next = type("missing/Next", ACC_PUBLIC, "java/lang/Object");
            loader.define(next, 0, next.length);
            assertThat(ClassDefinitionContext.take(loader, "missing/Next").complete()).isTrue();
          } finally {
            TestAgent.getInstrumentation().removeTransformer(observer);
          }
        });
  }

  @Test
  void circularHierarchyDoesNotOverflow() {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put("cycle/A", type("cycle/A", ACC_PUBLIC, "cycle/B"));
    classes.put("cycle/B", type("cycle/B", ACC_PUBLIC, "cycle/A"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    assertThatThrownBy(() -> loader.loadClass("cycle.A")).isInstanceOf(LinkageError.class);
  }

  @Test
  void noClassInitialisation() throws Exception {
    String property = "preload.test.initialized";
    System.clearProperty(property);
    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        "init/Parent",
        type("init/Parent", ACC_PUBLIC, "java/lang/Object", property, new String[0]));
    classes.put(
        "init/I",
        type(
            "init/I",
            ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT,
            "java/lang/Object",
            property,
            new String[0]));
    classes.put("init/Child", type("init/Child", ACC_PUBLIC, "init/Parent", "init/I"));
    HierarchyFixtures.loader(classes).loadClass("init.Child");
    assertThat(System.getProperty(property)).isNull();
  }

  @Test
  void defineNestedInTransformerCallback() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    for (String name : new String[] {"nested/Outer", "nested/Inner", "nested/Next"}) {
      classes.put(name, type(name, ACC_PUBLIC, "java/lang/Object"));
    }
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    List<String> transformed = new ArrayList<>();
    List<ClassDefinitionContext> contexts = new ArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    ClassFileTransformer observer =
        capture(
            loader,
            (name, bytes) -> {
              transformed.add(name);
              try {
                if (name.equals("nested/Outer")) {
                  loader.loadClass("nested.Inner");
                }
                contexts.add(ClassDefinitionContext.take(loader, name));
              } catch (Throwable t) {
                failure.set(t);
              }
            });
    TestAgent.getInstrumentation().addTransformer(observer);
    try {
      loader.loadClass("nested.Outer");
      loader.loadClass("nested.Next");
      assertThat(failure.get()).isNull();
      assertThat(transformed).containsExactly("nested/Outer", "nested/Next");
      assertThat(contexts)
          .allSatisfy(
              c -> {
                assertThat(c).isNotNull();
                assertThat(c.complete()).isTrue();
              });
    } finally {
      TestAgent.getInstrumentation().removeTransformer(observer);
    }
  }

  @Test
  void failedPreloadPublishesIncompleteContext() throws Exception {
    onFreshThread(
        () -> {
          Map<String, byte[]> classes = new HashMap<>();
          byte[] complete = type("failed/Child", ACC_PUBLIC, "java/lang/Object");
          byte[] incomplete =
              type("failed/Child", ACC_PUBLIC, "java/lang/Object", "failed/Missing");
          HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
          ClassPreloader.beforeDefine(loader, complete, 0, complete.length);
          ClassPreloader.beforeDefine(loader, incomplete, 0, incomplete.length);
          ClassDefinitionContext latest = ClassDefinitionContext.take(loader, "failed/Child");
          assertThat(latest.complete()).isFalse();
          assertThat(latest.payload()).isNull();
          assertThat(latest.interfaces()).containsExactly("failed/Missing");
          assertThat(ClassDefinitionContext.take(loader, "failed/Child").complete()).isTrue();
        });
  }

  @Test
  void throwingListenerPublishesIncompleteContext() {
    RecordingListener.INSTANCE.behavior(
        (l, a, n, s, i) -> {
          throw new AssertionError("listener");
        });
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    byte[] bytes = type("throwing/Child", ACC_PUBLIC, "java/lang/Object");
    loader.define(bytes, 0, bytes.length);
    ClassDefinitionContext context = ClassDefinitionContext.take(loader, "throwing/Child");
    assertThat(context.complete()).isFalse();
    assertThat(context.payload()).isNull();
  }

  @Test
  void staleContextIsBounded() throws Exception {
    onFreshThread(
        () -> {
          HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
          for (int i = 0; i < 30; i++) {
            byte[] bytes = type("java/stale/Rejected" + i, ACC_PUBLIC, "java/lang/Object");
            assertThatThrownBy(() -> loader.define(bytes, 0, bytes.length))
                .isInstanceOf(SecurityException.class);
          }
          assertThat(ClassDefinitionContext.take(loader, "unrelated/Missing")).isNull();
          int found = 0;
          for (int i = 29; i >= 0; i--) {
            if (ClassDefinitionContext.take(loader, "java/stale/Rejected" + i) != null) {
              found++;
            }
          }
          assertThat(found).isEqualTo(4);
        });
  }

  @Test
  void activeFramesUseLoaderIdentityAndAreCleared() throws Exception {
    onFreshThread(
        () -> {
          ClassLoader first = HierarchyFixtures.loader(Collections.emptyMap());
          ClassLoader second = HierarchyFixtures.loader(Collections.emptyMap());
          for (int i = 0; i < 20; i++) {
            assertThat(ClassDefinitionContext.enter(first, "guard/Type" + i)).isTrue();
          }
          assertThat(ClassDefinitionContext.enter(first, "guard/Type0")).isFalse();
          assertThat(ClassDefinitionContext.enter(second, "guard/Type0")).isTrue();
          ClassDefinitionContext.exit();
          for (int i = 0; i < 20; i++) {
            ClassDefinitionContext.exit();
          }
          assertThat(ClassDefinitionContext.enter(first, "guard/Type0")).isTrue();
          ClassDefinitionContext.exit();
        });
  }

  @Test
  @SuppressFBWarnings(
      value = "DM_GC",
      justification = "Verifies a stale context does not prevent class-loader collection.")
  void staleContextDoesNotPinLoader() throws Exception {
    CountDownLatch ready = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<WeakReference<ClassLoader>> weak = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                weak.set(leaveStaleContext());
                ready.countDown();
                release.await();
              } catch (Throwable t) {
                failure.set(t);
              }
            });
    thread.start();
    try {
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      RecordingListener.INSTANCE
          .reset(); // Test records intentionally retain their observed loaders.
      for (int i = 0; i < 100 && weak.get().get() != null; i++) {
        System.gc();
        Thread.sleep(10);
      }
      assertThat(weak.get().get()).isNull();
    } finally {
      release.countDown();
      thread.join(10000);
    }
    assertThat(failure.get()).isNull();
  }

  private static WeakReference<ClassLoader> leaveStaleContext() {
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    byte[] bytes = type("java/stale/Unpinned", ACC_PUBLIC, "java/lang/Object");
    try {
      loader.define(bytes, 0, bytes.length);
    } catch (SecurityException expected) {
    }
    return new WeakReference<>(loader);
  }

  @Test
  void observerInApplicationLoader() {
    ClassLoader loader = getClass().getClassLoader();
    byte[] bytes = type("application/Observed", ACC_PUBLIC, "java/lang/Object");
    ClassInjector.injectClass("application.Observed", bytes, loader);
    assertThat(ClassDefinitionContext.take(loader, "application/Observed").complete()).isTrue();
  }

  @Test
  void concurrentDefinesInNonParallelCapableLoader() throws Exception {
    Map<String, byte[]> family = HierarchyFixtures.family("concurrent");
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(family);
    OrderRecordingTransformer observer = new OrderRecordingTransformer(loader);
    TestAgent.getInstrumentation().addTransformer(observer);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        final int seed = i;
        futures.add(
            pool.submit(
                () -> {
                  loadShuffled(family, loader, seed);
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      assertOrdered(family.keySet(), observer.order);
    } finally {
      pool.shutdownNow();
      TestAgent.getInstrumentation().removeTransformer(observer);
    }
  }

  static void assertOrdered(Set<String> names, List<ClassHeader> order) {
    Set<String> seen = new HashSet<>();
    for (ClassHeader header : order) {
      if (names.contains(header.superName)) {
        assertThat(seen).as("superclass of %s", header.className).contains(header.superName);
      }
      for (String iface : header.interfaces) {
        if (names.contains(iface)) {
          assertThat(seen).as("interface of %s", header.className).contains(iface);
        }
      }
      assertThat(seen.add(header.className)).as("one transform for %s", header.className).isTrue();
    }
    assertThat(seen).containsExactlyInAnyOrderElementsOf(names);
  }

  private static void loadShuffled(Map<String, byte[]> family, ClassLoader loader, int seed)
      throws ClassNotFoundException {
    List<String> names = new ArrayList<>(family.keySet());
    Collections.shuffle(names, new Random(seed));
    for (String name : names) {
      Class.forName(name.replace('/', '.'), false, loader);
    }
  }

  static ClassFileTransformer capture(ClassLoader target, BiConsumer<String, byte[]> callback) {
    return new ClassFileTransformer() {
      @Override
      public byte[] transform(
          ClassLoader loader,
          String name,
          Class<?> redefined,
          ProtectionDomain domain,
          byte[] bytes) {
        if (loader == target && redefined == null) {
          callback.accept(name, bytes);
        }
        return null;
      }
    };
  }

  private static void onFreshThread(Runnable action) throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                action.run();
              } catch (Throwable t) {
                failure.set(t);
              }
            });
    thread.start();
    thread.join(30000);
    assertThat(thread.isAlive()).isFalse();
    if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
  }
}
