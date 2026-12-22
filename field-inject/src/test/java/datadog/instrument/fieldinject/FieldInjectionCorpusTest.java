package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.objectweb.asm.Opcodes.ACC_INTERFACE;

import datadog.instrument.testing.ClassLoadingCorpus;
import datadog.instrument.testing.TestAgent;
import datadog.instrument.utils.JVM;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.net.URLClassLoader;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;

class FieldInjectionCorpusTest {
  static final String[] KEYS = {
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
    "org.apache.hc.core5.http.message.BasicHttpRequest"
  };
  private static ClassLoadingCorpus corpus;
  private static Oracle oracle;
  private static FieldInjectDecider inspector;
  private static InjectableStores stores;
  private static final List<Class<?>> preAgentParents = new ArrayList<>();

  @BeforeAll
  static void enable() throws Exception {
    if (JVM.atLeastJava(17)) {
      corpus = ClassLoadingCorpus.read();
      try (URLClassLoader resources = corpus.newLoader()) {
        oracle = new Oracle(resources, new HashSet<>(corpus.names));
        for (String name : corpus.names) {
          oracle.applicable(name);
        }
        for (String name : oracle.nonCorpus) {
          try {
            preAgentParents.add(
                Class.forName(name, false, ClassLoader.getSystemClassLoader().getParent()));
          } catch (ClassNotFoundException | LinkageError absent) {
          }
        }
      }
    }
    Map<String, Set<String>> index = new LinkedHashMap<>();
    for (String key : KEYS) {
      index.put(key, Collections.singleton("java.lang.Object"));
    }
    stores = InjectableStores.snapshot(index);
    inspector = new FieldInjectDecider(stores, n -> false, true, "java/lang/$Datadog$KeyWithValue");
    FieldInjector.enableFieldInjection(TestAgent.getInstrumentation(), index, n -> false);
  }

  @Test
  void anonymousClassesSkipped() {
    Runnable lambda = () -> {};
    lambda.run();
    assertThat(lambda.getClass().getInterfaces())
        .extracting(Class::getName)
        .doesNotContain(
            "java.lang.$Datadog$KeyWithValue", "java.lang.$Datadog$KeyWithValue$Detached");
  }

  @Test
  void decisionsMatchResourceOracle() throws Exception {
    assumeTrue(JVM.atLeastJava(17));
    for (Class<?> parent : preAgentParents) {
      assertThat(inspector.coverage(parent)).as("pre-agent parent %s", parent.getName()).isEmpty();
    }
    try (URLClassLoader loader = corpus.newLoader()) {
      Set<String> transformed = new HashSet<>();
      ClassFileTransformer observer =
          new ClassFileTransformer() {
            @Override
            public byte[] transform(
                ClassLoader l, String name, Class<?> c, ProtectionDomain p, byte[] b) {
              if (l == loader && c == null) {
                transformed.add(name);
              }
              return null;
            }
          };
      TestAgent.getInstrumentation().addTransformer(observer);
      try {
        int loaded = 0;
        int injected = 0;
        for (String name : corpus.names) {
          Class<?> type;
          try {
            type = Class.forName(name, false, loader);
          } catch (ClassNotFoundException | LinkageError absent) {
            continue;
          }
          loaded++;
          assertThat(transformed).contains(name.replace('.', '/'));
          Set<String> expected = oracle.declared(name);
          Set<String> actual = declared(type);
          assertThat(actual).as("declared stores for %s", name).isEqualTo(expected);
          if (!actual.isEmpty()) {
            injected++;
          }
        }
        assertThat(loaded).isGreaterThan(9000);
        assertThat(injected).isGreaterThan(500);
        System.out.printf(
            "Corpus decisions: %d loaded, %d injected, zero oracle mismatches%n", loaded, injected);
      } finally {
        TestAgent.getInstrumentation().removeTransformer(observer);
      }
    }
  }

  private static Set<String> declared(Class<?> type) {
    boolean normal = false;
    boolean detached = false;
    for (Class<?> iface : type.getInterfaces()) {
      normal |= iface.getName().equals(inspector.keyName);
      detached |= iface.getName().equals(inspector.detachedKeyName);
    }
    if (!normal && !detached) {
      return Collections.emptySet();
    }
    long[] bits = inspector.coverage(type).clone();
    if (!detached) {
      long[] inherited = inspector.coverage(type.getSuperclass());
      for (int i = 0; i < inherited.length; i++) {
        bits[i] &= ~inherited[i];
      }
    }
    Set<String> result = new HashSet<>();
    for (String key : KEYS) {
      if (FieldInjectDecider.has(bits, stores.keyTypes().apply(key))) {
        result.add(key);
      }
    }
    return result;
  }

  /** Independent resource parser and set-based oracle; deliberately does not use the decider. */
  private static final class Oracle {
    private final ClassLoader resources;
    private final Set<String> corpusNames;
    private final Set<String> keys = new HashSet<>(java.util.Arrays.asList(KEYS));
    private final Map<String, Set<String>> applicability = new HashMap<>();
    private final Map<String, String> supers = new HashMap<>();
    private final Set<String> interfaces = new HashSet<>();
    final Set<String> nonCorpus = new HashSet<>();

    Oracle(ClassLoader resources, Set<String> corpusNames) {
      this.resources = resources;
      this.corpusNames = corpusNames;
    }

    Set<String> applicable(String name) throws Exception {
      Set<String> cached = applicability.get(name);
      if (cached != null) {
        return cached;
      }
      Set<String> result = new HashSet<>();
      applicability.put(name, result);
      if (!corpusNames.contains(name)) {
        nonCorpus.add(name);
      }
      try (InputStream input = resources.getResourceAsStream(name.replace('.', '/') + ".class")) {
        if (input == null) {
          return result;
        }
        ClassReader reader = new ClassReader(JVM.readAllBytes(input));
        if (keys.contains(name)) {
          result.add(name);
        }
        if ((reader.getAccess() & ACC_INTERFACE) != 0) {
          interfaces.add(name);
        }
        String parent = reader.getSuperName();
        if (parent != null) {
          parent = parent.replace('/', '.');
          supers.put(name, parent);
          result.addAll(applicable(parent));
        }
        for (String iface : reader.getInterfaces()) {
          result.addAll(applicable(iface.replace('/', '.')));
        }
      }
      return result;
    }

    Set<String> declared(String name) {
      if (interfaces.contains(name)) {
        return Collections.emptySet();
      }
      Set<String> result = new HashSet<>(applicability.get(name));
      String parent = supers.get(name);
      if (parent != null && corpusNames.contains(parent)) {
        result.removeAll(applicability.get(parent));
      }
      return result;
    }
  }
}
