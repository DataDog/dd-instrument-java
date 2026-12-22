/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.testing;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** The transitive, reproducibly shuffled class-loading workload used by tests and benchmarks. */
public final class ClassLoadingCorpus {
  /** Jar URLs, suitable for an isolated URLClassLoader. */
  public final URL[] jars;

  /** Unique binary names, sorted and then shuffled with seed 42. */
  public final List<String> names;

  private ClassLoadingCorpus(URL[] jars, List<String> names) {
    this.jars = jars;
    this.names = Collections.unmodifiableList(names);
  }

  /**
   * @return a fresh loader over the corpus, isolated from application-loader dependencies
   */
  @SuppressFBWarnings(
      value = "DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED",
      justification = "Test and benchmark loaders deliberately use the caller's protection domain.")
  public URLClassLoader newLoader() {
    return new URLClassLoader(jars, ClassLoader.getSystemClassLoader().getParent());
  }

  /**
   * Reads the jars in the directory supplied by the corpus convention plugin.
   *
   * @return the corpus's jar URLs and class names
   * @throws IOException if the directory is absent, empty or unreadable
   */
  public static ClassLoadingCorpus read() throws IOException {
    String directory = System.getProperty("preload.corpus");
    if (directory == null) {
      throw new IOException("preload.corpus is not configured");
    }
    File[] files = new File(directory).listFiles(file -> file.getName().endsWith(".jar"));
    if (files == null || files.length == 0) {
      throw new IOException("No corpus jars in " + directory);
    }
    Arrays.sort(files, Comparator.comparing(File::getName));
    URL[] jars = new URL[files.length];
    Set<String> unique = new TreeSet<>();
    for (int i = 0; i < files.length; i++) {
      jars[i] = files[i].toURI().toURL();
      try (JarFile jar = new JarFile(files[i])) {
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
          String name = entries.nextElement().getName();
          if (name.endsWith(".class")
              && !name.startsWith("META-INF/")
              && !name.endsWith("module-info.class")
              && !name.endsWith("package-info.class")) {
            unique.add(name.substring(0, name.length() - 6).replace('/', '.'));
          }
        }
      }
    }
    List<String> names = new ArrayList<>(unique);
    Collections.shuffle(names, new Random(42));
    return new ClassLoadingCorpus(jars, names);
  }
}
