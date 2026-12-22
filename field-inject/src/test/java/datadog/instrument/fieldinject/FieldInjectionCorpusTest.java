package datadog.instrument.fieldinject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.objectweb.asm.Opcodes.ACC_INTERFACE;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.glue.ObjectStoreGlue;
import datadog.instrument.testing.TestAgent;
import datadog.instrument.utils.JVM;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Field injection over the Spring corpus, checked against a class-file oracle. Own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // corpus loader
class FieldInjectionCorpusTest {

  /** The spec's 19 key types: a mix of classes and interfaces, JDK and library. */
  static final List<String> KEY_TYPES =
      Arrays.asList(
          "java.lang.Runnable",
          "java.util.concurrent.Future",
          "java.lang.AutoCloseable",
          "java.util.AbstractMap",
          "java.lang.Thread",
          "jakarta.servlet.ServletRequest",
          "jakarta.servlet.http.HttpServletResponse",
          "org.apache.catalina.connector.Request",
          "org.reactivestreams.Subscriber",
          "reactor.core.publisher.Mono",
          "reactor.core.publisher.Flux",
          "com.fasterxml.jackson.core.JsonParser",
          "com.fasterxml.jackson.databind.JsonDeserializer",
          "org.springframework.beans.factory.BeanFactory",
          "org.springframework.context.support.AbstractApplicationContext",
          "org.springframework.web.servlet.HandlerAdapter",
          "org.springframework.web.server.WebFilter",
          "org.apache.hc.core5.http.HttpRequest",
          "org.apache.hc.core5.http.message.BasicHttpRequest");

  static InjectableStores stores;
  static FieldInjectDecider replay;
  static final Map<String, byte[]> corpus = new LinkedHashMap<>();
  static final List<Class<?>> preloadedJdkParents = new ArrayList<>();
  static File[] jars;

  @BeforeAll
  static void enable() throws Exception {
    Map<String, Set<String>> storeMap = new LinkedHashMap<>();
    for (String keyType : KEY_TYPES) {
      storeMap.put(keyType, Collections.singleton("test.Value"));
    }

    if (JVM.atLeastJava(17)) {
      jars = new File(System.getProperty("preload.corpus")).listFiles((d, n) -> n.endsWith(".jar"));
      assertTrue(jars != null && jars.length > 0, "corpus jars");
      Arrays.sort(jars);
      readCorpus(jars);
      // load every JDK parent the corpus names before enable, so they're never injected
      Set<String> jdkParents = new TreeSet<>();
      for (byte[] bytecode : corpus.values()) {
        ClassHeader header = ClassFile.header(bytecode);
        if (header.superName != null && !corpus.containsKey(header.superName)) {
          jdkParents.add(header.superName);
        }
        for (String iface : header.interfaces) {
          if (!corpus.containsKey(iface)) {
            jdkParents.add(iface);
          }
        }
      }
      ClassLoader platform = ClassLoader.getSystemClassLoader().getParent();
      for (String name : jdkParents) {
        try {
          preloadedJdkParents.add(Class.forName(name.replace('/', '.'), false, platform));
        } catch (Throwable missing) {
          // optional dependency outside the corpus; the corpus classes using it can't load
        }
      }
    }

    FieldInjector.enableFieldInjection(TestAgent.getInstrumentation(), storeMap, name -> false);

    // replay is deterministic, so an identical decider reproduces the installed one's coverage
    stores = InjectableStores.snapshot(storeMap);
    String keyClass =
        bootDispatchSelected()
            ? ObjectStoreGlue.KEY_ID.replace('.', '/')
            : "datadog/instrument/fieldinject/KeyWithValue";
    replay = new FieldInjectDecider(stores, name -> false, true, keyClass);
  }

  private static boolean bootDispatchSelected() {
    try {
      Class.forName(ObjectStoreGlue.DISPATCH_ID, false, null);
      return true;
    } catch (Throwable e) {
      return false;
    }
  }

  @Test
  void anonymousClassesSkipped() {
    // Runnable is a key type: on 8 this lambda reaches the transformer with a null name
    Supplier<Runnable> supplier = () -> () -> {};
    Runnable lambda = supplier.get();
    lambda.run();
    for (Class<?> type : Arrays.asList(supplier.getClass(), lambda.getClass())) {
      for (Class<?> iface : type.getInterfaces()) {
        assertFalse(iface.getName().contains("KeyWithValue"), type + " was injected");
      }
    }
  }

  @Test
  void decisionsMatchResourceOracle() throws Exception {
    assumeTrue(JVM.atLeastJava(17)); // the corpus is Spring 7

    for (Class<?> parent : preloadedJdkParents) {
      assertTrue(FieldInjectDecider.isEmpty(replay.coverage(parent)), parent + " was injected");
    }

    List<String> names = new ArrayList<>(corpus.keySet());
    Collections.sort(names);
    Collections.shuffle(names, new Random(42));
    URL[] urls = new URL[jars.length];
    for (int i = 0; i < jars.length; i++) {
      urls[i] = jars[i].toURI().toURL();
    }

    Oracle oracle = new Oracle();
    List<String> mismatches = new ArrayList<>();
    int loaded = 0;
    int declaring = 0;
    try (URLClassLoader loader =
        new URLClassLoader(urls, ClassLoader.getSystemClassLoader().getParent())) {
      for (String name : names) {
        Class<?> type;
        try {
          type = Class.forName(name.replace('/', '.'), false, loader);
        } catch (Throwable e) {
          continue;
        }
        loaded++;
        Set<String> expected = oracle.declared(name);
        Set<String> actual = declaredKeys(type);
        if (!actual.isEmpty()) {
          declaring++;
        }
        if (!expected.equals(actual)) {
          mismatches.add(name + " expected " + expected + " but was " + actual);
        }
      }
    }
    assertTrue(loaded > 5000, "loaded " + loaded);
    assertTrue(declaring > 100, "declaring " + declaring);
    assertEquals(
        Collections.emptyList(),
        mismatches.subList(0, Math.min(20, mismatches.size())),
        mismatches.size() + " mismatches");
  }

  /** Key types whose stores the class declared, reconstructed from its own marker. */
  static Set<String> declaredKeys(Class<?> type) {
    BitSet declared = new BitSet();
    for (Class<?> iface : type.getInterfaces()) {
      if (iface.getName().equals(replay.keyClassName)) {
        declared = BitSet.valueOf(replay.coverage(type));
        declared.andNot(BitSet.valueOf(replay.coverage(type.getSuperclass())));
      } else if (iface.getName().equals(replay.detachedClassName)) {
        declared = BitSet.valueOf(replay.coverage(type));
      }
    }
    Set<String> keys = new TreeSet<>();
    for (String keyType : KEY_TYPES) {
      int ordinal = stores.keyTypes().apply(keyType);
      long[] keyBit = new long[(ordinal >>> 6) + 1];
      keyBit[ordinal >>> 6] |= 1L << ordinal;
      if (BitSet.valueOf(stores.storesForKeys(keyBit)).intersects(declared)) {
        keys.add(keyType);
      }
    }
    return keys;
  }

  /**
   * Expected decisions from class-file headers: corpus from the jars, JDK from system resources.
   */
  static final class Oracle {
    private final Set<String> keyTypes = new HashSet<>(KEY_TYPES);
    private final Map<String, Set<String>> assignable = new HashMap<>();
    private final Map<String, Set<String>> coverage = new HashMap<>();

    /** Applicable key types minus those covered by the superclass; never for interfaces. */
    Set<String> declared(String name) {
      ClassHeader header = ClassFile.header(corpus.get(name));
      if ((header.access & ACC_INTERFACE) != 0) {
        return Collections.emptySet();
      }
      Set<String> declared = new TreeSet<>(assignable(name));
      if (header.superName != null) {
        declared.removeAll(coverage(header.superName));
      }
      return declared;
    }

    /** JDK classes are uncovered: they were all loaded before enable. */
    Set<String> coverage(String name) {
      if (!corpus.containsKey(name)) {
        return Collections.emptySet();
      }
      Set<String> known = coverage.get(name);
      if (known == null) {
        ClassHeader header = ClassFile.header(corpus.get(name));
        known = new TreeSet<>(declared(name));
        if (header.superName != null) {
          known.addAll(coverage(header.superName));
        }
        coverage.put(name, known);
      }
      return known;
    }

    Set<String> assignable(String name) {
      Set<String> known = assignable.get(name);
      if (known == null) {
        known = new TreeSet<>();
        String dotted = name.replace('/', '.');
        if (keyTypes.contains(dotted)) {
          known.add(dotted);
        }
        byte[] bytecode = corpus.containsKey(name) ? corpus.get(name) : jdkClassFile(name);
        if (bytecode != null) {
          ClassHeader header = ClassFile.header(bytecode);
          if (header.superName != null) {
            known.addAll(assignable(header.superName));
          }
          for (String iface : header.interfaces) {
            known.addAll(assignable(iface));
          }
        }
        assignable.put(name, known);
      }
      return known;
    }
  }

  @Nullable
  private static byte[] jdkClassFile(String name) {
    try (InputStream in = ClassLoader.getSystemResourceAsStream(name + ".class")) {
      return in != null ? readAll(in) : null;
    } catch (IOException e) {
      return null;
    }
  }

  /** Reads each class in the jars, first jar wins, skipping META-INF, module-info, package-info. */
  private static void readCorpus(File[] jars) throws IOException {
    for (File jar : jars) {
      try (JarFile jarFile = new JarFile(jar)) {
        Enumeration<JarEntry> entries = jarFile.entries();
        while (entries.hasMoreElements()) {
          JarEntry entry = entries.nextElement();
          String entryName = entry.getName();
          if (!entryName.endsWith(".class")
              || entryName.startsWith("META-INF/")
              || entryName.endsWith("module-info.class")
              || entryName.endsWith("package-info.class")) {
            continue;
          }
          String name = entryName.substring(0, entryName.length() - ".class".length());
          if (!corpus.containsKey(name)) {
            try (InputStream in = jarFile.getInputStream(entry)) {
              corpus.put(name, readAll(in));
            }
          }
        }
      }
    }
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    for (int n; (n = in.read(buf)) >= 0; ) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }
}
