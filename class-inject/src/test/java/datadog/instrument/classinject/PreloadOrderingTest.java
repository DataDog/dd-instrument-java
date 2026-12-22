package datadog.instrument.classinject;

import static datadog.instrument.classinject.HierarchyFixtures.clazz;
import static datadog.instrument.classinject.HierarchyFixtures.iface;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.objectweb.asm.Opcodes.V1_8;

import datadog.instrument.classinject.HierarchyFixtures.Family;
import datadog.instrument.classinject.HierarchyFixtures.MapLoader;
import datadog.instrument.classinject.PreloadTestSupport.TestLoader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // test loaders
class PreloadOrderingTest {

  private static final Instrumentation inst = TestAgent.getInstrumentation();

  private final List<ClassFileTransformer> transformers = new ArrayList<>();

  @BeforeAll
  static void enablePreloading() {
    PreloadTestSupport.enable();
  }

  @AfterEach
  void reset() {
    for (ClassFileTransformer transformer : transformers) {
      inst.removeTransformer(transformer);
    }
    RecordingListener.INSTANCE.reset();
  }

  private OrderRecordingTransformer recordOrder(ClassLoader loader) {
    OrderRecordingTransformer transformer = new OrderRecordingTransformer(l -> l == loader);
    transformers.add(transformer);
    inst.addTransformer(transformer);
    return transformer;
  }

  @Test
  void parentsTransformBeforeChildrenInShuffledOrder() throws Exception {
    Family family = HierarchyFixtures.family("shuffled", 200, 7);
    MapLoader loader = new MapLoader(family.bytecode);
    OrderRecordingTransformer transformer = recordOrder(loader);

    for (String name : family.shuffledNames(42)) {
      Class.forName(name, false, loader);
    }

    transformer.assertParentsFirst(family.parents, family.bytecode.keySet());
  }

  @Test
  void contextIsHandedToTransformer() throws Exception {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("handed/I", iface("handed/I"));
    bytecode.put("handed/P", clazz("handed/P", "java/lang/Object"));
    bytecode.put("handed/C", clazz("handed/C", "handed/P", "handed/I", "java/lang/Runnable"));
    MapLoader loader = new MapLoader(bytecode);
    OrderRecordingTransformer transformer = recordOrder(loader);
    RecordingListener.INSTANCE.behave(r -> "payload:" + r.className);

    Class<?> child = Class.forName("handed.C", false, loader);

    RecordingListener.Record record = recordFor(loader, "handed/C");
    assertThat(record.superClass).isSameAs(child.getSuperclass());
    assertThat(record.interfaces).containsExactly(child.getInterfaces());
    ClassDefinitionContext context = transformer.contexts.get("handed/C");
    assertThat(context).isNotNull();
    assertThat(context.complete()).isTrue();
    assertThat(context.payload()).isEqualTo("payload:handed/C");
    assertThat(context.className()).isEqualTo("handed/C");
    assertThat(context.superName()).isEqualTo("handed/P");
    assertThat(context.interfaces()).containsExactly("handed/I", "java/lang/Runnable");

    // superclass java/lang/Object is passed as Object.class
    assertThat(recordFor(loader, "handed/P").superClass).isSameAs(Object.class);
  }

  @Test
  @SuppressFBWarnings("DM_GC") // the loader must be collected
  void staleContextDoesNotPinLoader() throws Exception {
    AtomicReference<WeakReference<ClassLoader>> loaderRef = new AtomicReference<>();
    CountDownLatch defined = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread thread =
        new Thread(
            () -> {
              TestLoader loader = new TestLoader();
              loaderRef.set(new WeakReference<>(loader));
              byte[] bytes = clazz("java/Prohibited", "java/lang/Object");
              try {
                loader.defineNamed("java.Prohibited", bytes);
              } catch (SecurityException expected) {
                // rejected by preDefineClass, after the hook pushed its context
              }
              loader = null;
              defined.countDown();
              awaitQuietly(release);
            });
    thread.start();
    try {
      assertThat(defined.await(30, TimeUnit.SECONDS)).isTrue();
      RecordingListener.INSTANCE.reset(); // records hold loaders
      for (int i = 0; i < 20 && loaderRef.get().get() != null; i++) {
        System.gc();
        Thread.sleep(50);
      }
      assertThat(loaderRef.get().get()).isNull();
    } finally {
      release.countDown();
      thread.join();
    }
  }

  @Test
  void byteArrayOffsetsAreHonoured() {
    byte[] bytes = clazz("offsets/C", "java/lang/Object");
    byte[] buf = new byte[bytes.length + 11];
    Arrays.fill(buf, (byte) 0x5A);
    System.arraycopy(bytes, 0, buf, 7, bytes.length);
    TestLoader loader = new TestLoader();
    OrderRecordingTransformer transformer = recordOrder(loader);

    loader.define(buf, 7, bytes.length);

    assertThat(recordFor(loader, "offsets/C")).isNotNull();
    assertThat(transformer.contexts.get("offsets/C").complete()).isTrue();
  }

  @Test
  void missingSuperclassFailsLikeWithoutAgent() throws Exception {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("missing/C", clazz("missing/C", "missing/Absent"));
    bytecode.put("missing/D", clazz("missing/D", "java/lang/Object"));
    MapLoader loader = new MapLoader(bytecode);
    OrderRecordingTransformer transformer = recordOrder(loader);

    runOnNewThread(
        () -> {
          assertThatThrownBy(() -> Class.forName("missing.C", false, loader))
              .isInstanceOf(NoClassDefFoundError.class)
              .hasMessageContaining("missing/Absent");
          assertThat(transformer.order).containsExactly("missing/C");
          assertThat(transformer.contexts.get("missing/C").complete()).isFalse();
          assertThat(RecordingListener.INSTANCE.recordsFor(loader)).isEmpty();

          Class.forName("missing.D", false, loader);
          assertThat(transformer.contexts.get("missing/D").complete()).isTrue();
        });
  }

  @Test
  void missingAncestorIsNotRetriedPerLevel() throws Exception {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("deep/C", clazz("deep/C", "deep/Absent"));
    bytecode.put("deep/D", clazz("deep/D", "deep/C"));
    bytecode.put("deep/E", clazz("deep/E", "deep/D"));
    Map<String, Integer> lookups = new HashMap<>();
    MapLoader loader =
        new MapLoader(bytecode) {
          @Override
          protected Class<?> findClass(String name) throws ClassNotFoundException {
            lookups.merge(name, 1, Integer::sum);
            return super.findClass(name);
          }
        };

    runOnNewThread(
        () -> {
          assertThatThrownBy(() -> Class.forName("deep.E", false, loader))
              .isInstanceOf(NoClassDefFoundError.class);
          // without the agent each is looked up once; a failed preload must not double that per
          // level (2^k lookups of the missing class for a class k levels above it)
          assertThat(lookups.get("deep.Absent")).isLessThanOrEqualTo(4);
          assertThat(lookups.get("deep.C")).isLessThanOrEqualTo(3);
          assertThat(lookups.get("deep.D")).isLessThanOrEqualTo(2);

          // a failed preload is never a definitive negative
          bytecode.put("deep/Absent", clazz("deep/Absent", "java/lang/Object"));
          assertThat(Class.forName("deep.E", false, loader).getSuperclass().getName())
              .isEqualTo("deep.D");
        });
  }

  @Test
  void missingParentIsRememberedAcrossSuccessfulDefines() throws Exception {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("sibling/X1", clazz("sibling/X1", "sibling/Absent"));
    bytecode.put("sibling/Ok", clazz("sibling/Ok", "java/lang/Object"));
    bytecode.put("sibling/X2", clazz("sibling/X2", "sibling/Absent"));
    bytecode.put("sibling/Y", clazz("sibling/Y", "sibling/Absent"));
    Map<String, Integer> lookups = new HashMap<>();
    MapLoader loader =
        new MapLoader(bytecode) {
          @Override
          protected Class<?> findClass(String name) throws ClassNotFoundException {
            lookups.merge(name, 1, Integer::sum);
            return super.findClass(name);
          }
        };
    OrderRecordingTransformer transformer = recordOrder(loader);

    runOnNewThread(
        () -> {
          assertThatThrownBy(() -> Class.forName("sibling.X1", false, loader))
              .isInstanceOf(NoClassDefFoundError.class);
          Class.forName("sibling.Ok", false, loader);
          assertThat(transformer.contexts.get("sibling/Ok").complete()).isTrue();
          assertThatThrownBy(() -> Class.forName("sibling.X2", false, loader))
              .isInstanceOf(NoClassDefFoundError.class);
          // many classes often share one missing parent (an optional jar left off the class
          // path): an unrelated successful define in between must not make X2 preload it again
          assertThat(lookups.get("sibling.Absent")).isEqualTo(3);
          assertThat(transformer.contexts.get("sibling/X2").complete()).isFalse();

          // once the parent is defined it is no longer remembered as failed
          bytecode.put("sibling/Absent", clazz("sibling/Absent", "java/lang/Object"));
          Class.forName("sibling.Absent", false, loader);
          Class.forName("sibling.Y", false, loader);
          assertThat(transformer.contexts.get("sibling/Y").complete()).isTrue();
        });
  }

  @Test
  void circularHierarchyDoesNotOverflow() {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("circular/A", clazz("circular/A", "circular/B"));
    bytecode.put("circular/B", clazz("circular/B", "circular/A"));
    MapLoader loader = new MapLoader(bytecode);

    assertThatThrownBy(() -> Class.forName("circular.A", false, loader))
        .isInstanceOf(LinkageError.class);
  }

  @Test
  void noClassInitialisation() throws Exception {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("noinit/P", clazz(V1_8, "noinit/P", "java/lang/Object", "noinit.P"));
    bytecode.put("noinit/Q", clazz(V1_8, "noinit/Q", "noinit/P", "noinit.Q"));
    bytecode.put("noinit/C", clazz(V1_8, "noinit/C", "noinit/Q", null));
    MapLoader loader = new MapLoader(bytecode);

    Class.forName("noinit.C", false, loader);

    assertThat(recordFor(loader, "noinit/C")).isNotNull();
    assertThat(System.getProperty("noinit.P")).isNull();
    assertThat(System.getProperty("noinit.Q")).isNull();
  }

  @Test
  void defineNestedInTransformerCallback() throws Exception {
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("nested/Trigger", clazz("nested/Trigger", "java/lang/Object"));
    bytecode.put("nested/P", clazz("nested/P", "java/lang/Object"));
    bytecode.put("nested/X", clazz("nested/X", "nested/P"));
    bytecode.put("nested/Next", clazz("nested/Next", "java/lang/Object"));
    MapLoader loader = new MapLoader(bytecode);
    OrderRecordingTransformer transformer = recordOrder(loader);
    AtomicReference<Throwable> nestedFailure = new AtomicReference<>();
    ClassFileTransformer loading =
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader l, String name, Class<?> r, ProtectionDomain pd, byte[] bytes) {
            if (l == loader && "nested/Trigger".equals(name)) {
              try {
                Class.forName("nested.X", false, loader);
              } catch (Throwable e) {
                nestedFailure.set(e);
              }
            }
            return null;
          }
        };
    transformers.add(loading);
    inst.addTransformer(loading);

    Class.forName("nested.Trigger", false, loader);
    assertThat(nestedFailure.get()).isNull();
    assertThat(Class.forName("nested.X", false, loader).getSuperclass().getName())
        .isEqualTo("nested.P");
    // classes loaded inside our own agent's transformer are never transformed
    assertThat(transformer.order).containsExactly("nested/Trigger");
    assertThat(transformer.contexts.get("nested/Trigger").complete()).isTrue();

    Class.forName("nested.Next", false, loader);
    assertThat(transformer.contexts.get("nested/Next").complete()).isTrue();
  }

  @Test
  void failedPreloadPublishesIncompleteContext() throws Exception {
    byte[] withMissingInterface = clazz("failed/C", "java/lang/Object", "failed/Absent");
    TestLoader loader = new TestLoader();
    OrderRecordingTransformer transformer = recordOrder(loader);
    RecordingListener.INSTANCE.behave(r -> "stale");

    runOnNewThread(
        () -> {
          // a mismatched name: the hook pushes a context for failed/C that is never taken
          byte[] stale = clazz("failed/C", "java/lang/Object");
          assertThatThrownBy(() -> loader.defineNamed("failed.Other", stale))
              .isInstanceOf(NoClassDefFoundError.class);
          assertThat(RecordingListener.INSTANCE.recordsFor(loader)).hasSize(1);

          assertThatThrownBy(() -> loader.define(withMissingInterface))
              .isInstanceOf(NoClassDefFoundError.class);
          assertThat(RecordingListener.INSTANCE.recordsFor(loader)).hasSize(1);
          ClassDefinitionContext context = transformer.contexts.get("failed/C");
          assertThat(context).isNotNull();
          assertThat(context.complete()).isFalse();
          assertThat(context.payload()).isNull();
        });
  }

  @Test
  void staleContextIsBounded() throws Exception {
    TestLoader loader = new TestLoader();
    OrderRecordingTransformer transformer = recordOrder(loader);

    runOnNewThread(
        () -> {
          for (int i = 0; i < 50; i++) {
            try {
              loader.defineNamed(
                  "java.Prohibited" + i, clazz("java/Prohibited" + i, "java/lang/Object"));
            } catch (SecurityException expected) {
              // leaves a stale entry
            }
            String name = "bounded/C" + i;
            loader.define(clazz(name, "java/lang/Object"));
            assertThat(transformer.contexts.get(name).complete()).isTrue();
            assertThat(pendingCount()).isLessThanOrEqualTo(4);
          }
        });
  }

  @Test
  void laterListenerIsIgnored() {
    RecordingListener later = new RecordingListener();
    ClassPreloader.enableClassPreloading(inst, later);
    TestLoader loader = new TestLoader();

    loader.define(clazz("later/C", "java/lang/Object"));

    assertThat(later.recordsFor(loader)).isEmpty();
    assertThat(recordFor(loader, "later/C")).isNotNull();
  }

  @Test
  void observerInApplicationLoader() throws Exception {
    ClassLoader appLoader = PreloadOrderingTest.class.getClassLoader();
    assertThat(appLoader).isSameAs(ClassPreloader.class.getClassLoader());
    OrderRecordingTransformer transformer = recordOrder(appLoader);
    String child = "datadog/instrument/classinject/AppLoadedChild";
    String parent = "datadog/instrument/classinject/AppLoadedParent";

    Class.forName(child.replace('/', '.'), false, appLoader);

    assertThat(transformer.order).containsSubsequence(parent, child);
    assertThat(transformer.contexts.get(child).complete()).isTrue();
    assertThat(recordFor(appLoader, child).superClass.getName())
        .isEqualTo(parent.replace('/', '.'));
  }

  @Test
  void concurrentDefinesInNonParallelCapableLoader() throws Exception {
    Family family = HierarchyFixtures.family("concurrent", 200, 11);
    MapLoader loader = new MapLoader(family.bytecode);
    OrderRecordingTransformer transformer = recordOrder(loader);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        List<String> names = family.shuffledNames(42 + t);
        futures.add(
            pool.submit(
                () -> {
                  for (String name : names) {
                    Class.forName(name, false, loader);
                  }
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    transformer.assertParentsFirst(family.parents, family.bytecode.keySet());
  }

  private static RecordingListener.Record recordFor(ClassLoader loader, String className) {
    for (RecordingListener.Record record : RecordingListener.INSTANCE.recordsFor(loader)) {
      if (record.className.equals(className)) {
        return record;
      }
    }
    return null;
  }

  /** Reads the current thread's pending-context count without a production accessor. */
  private static int pendingCount() throws Exception {
    Field holder = ClassDefinitionContext.class.getDeclaredField("STATE");
    holder.setAccessible(true);
    Object state = ((ThreadLocal<?>) holder.get(null)).get();
    Field size = state.getClass().getDeclaredField("pendingSize");
    size.setAccessible(true);
    return size.getInt(state);
  }

  interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void runOnNewThread(ThrowingRunnable task) throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              try {
                task.run();
              } catch (Throwable e) {
                failure.set(e);
              }
            });
    thread.start();
    thread.join(TimeUnit.SECONDS.toMillis(60));
    if (failure.get() instanceof Exception) {
      throw (Exception) failure.get();
    } else if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(60, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
