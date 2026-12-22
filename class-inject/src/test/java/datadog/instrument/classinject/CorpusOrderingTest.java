package datadog.instrument.classinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.instrument.testing.TestAgent;
import datadog.instrument.utils.JVM;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

/** Loads the Spring corpus in shuffled order and checks every class follows its parents. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // corpus loader
class CorpusOrderingTest {

  @Test
  void everyCorpusClassTransformedAfterItsParents() throws Exception {
    assumeTrue(JVM.atLeastJava(17)); // the corpus is Spring 7
    PreloadTestSupport.enable();

    File[] jars =
        new File(System.getProperty("preload.corpus")).listFiles((d, n) -> n.endsWith(".jar"));
    assertThat(jars).isNotEmpty();
    List<String> names = corpusClassNames(jars);
    URL[] urls = new URL[jars.length];
    for (int i = 0; i < jars.length; i++) {
      urls[i] = jars[i].toURI().toURL();
    }

    try (URLClassLoader loader =
        new URLClassLoader(urls, ClassLoader.getSystemClassLoader().getParent())) {
      OrderRecordingTransformer transformer = new OrderRecordingTransformer(l -> l == loader);
      TestAgent.getInstrumentation().addTransformer(transformer);
      List<Class<?>> loaded = new ArrayList<>();
      try {
        for (String name : names) {
          try {
            loaded.add(Class.forName(name, false, loader));
          } catch (Throwable ignore) {
            // only classes that load cleanly are checked
          }
        }
      } finally {
        TestAgent.getInstrumentation().removeTransformer(transformer);
      }

      Map<String, List<String>> parents = new HashMap<>();
      List<String> loadedNames = new ArrayList<>();
      for (Class<?> c : loaded) {
        List<String> inCorpus = new ArrayList<>();
        Class<?> superClass = c.getSuperclass();
        if (superClass != null && superClass.getClassLoader() == loader) {
          inCorpus.add(internalName(superClass));
        }
        for (Class<?> i : c.getInterfaces()) {
          if (i.getClassLoader() == loader) {
            inCorpus.add(internalName(i));
          }
        }
        parents.put(internalName(c), inCorpus);
        loadedNames.add(internalName(c));
      }
      assertThat(loaded.size()).isGreaterThan(5000);
      transformer.assertParentsFirst(parents, loadedNames);
    }
  }

  private static String internalName(Class<?> c) {
    return c.getName().replace('.', '/');
  }

  /** Every class in the jars, except module and package info, de-duplicated and shuffled. */
  private static List<String> corpusClassNames(File[] jars) throws Exception {
    TreeSet<String> names = new TreeSet<>();
    for (File jar : jars) {
      try (JarFile jarFile = new JarFile(jar)) {
        Enumeration<JarEntry> entries = jarFile.entries();
        while (entries.hasMoreElements()) {
          String entry = entries.nextElement().getName();
          if (entry.endsWith(".class")
              && !entry.startsWith("META-INF/")
              && !entry.endsWith("module-info.class")
              && !entry.endsWith("package-info.class")) {
            names.add(entry.substring(0, entry.length() - 6).replace('/', '.'));
          }
        }
      }
    }
    List<String> shuffled = new ArrayList<>(names);
    Collections.shuffle(shuffled, new Random(42));
    return shuffled;
  }
}
