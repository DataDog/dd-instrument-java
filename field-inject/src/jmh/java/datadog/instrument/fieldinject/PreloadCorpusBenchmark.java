package datadog.instrument.fieldinject;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.glue.ObjectStoreGlue;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.management.ObjectName;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Loads the Spring corpus (see the field-inject preload design, "Measurement corpus and harness")
 * through a fresh loader per pass, with field injection off, on, or with only the incomplete path
 * (transformer registered, preloading never enabled). Opt-in, needs Java 17+:
 *
 * <pre>
 * ./gradlew :field-inject:jmh -PjmhIncludes=PreloadCorpusBenchmark
 * </pre>
 *
 * <p>Each fork is a fresh JVM, so cold startup is the first pass of a run with no warm-up (e.g. JMH
 * {@code -wi 0 -i 1 -f 10}). Per-pass allocation is printed at the end of each trial; add {@code
 * -prof gc} for JMH's own allocation figures. In {@code incomplete} mode the trial also prints a
 * heap histogram of the parent-summary cache entries, showing how full the 4096-entry cache gets.
 *
 * <p>{@code resourceDelayMicros} makes resource lookups slow while class loading stays fast, the
 * asymmetry OSGi bundle loaders show: the normal path should stay flat, the incomplete path should
 * scale with the delay. {@code omitJars} leaves jars off the class path (comma-separated name
 * prefixes) so some defines hit failed preloads; the trial reports how many, the incomplete-path
 * walk time spent on them, and how many of them still defined.
 */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // corpus loaders
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(MILLISECONDS)
@Fork(
    value = 3,
    jvmArgs = {"-Xms1g", "-Xmx1g", "-XX:+UseParallelGC"})
@Warmup(iterations = 3)
@Measurement(iterations = 8)
public class PreloadCorpusBenchmark {

  /** The spec's 19 key types, one store each. */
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

  @Param({"off", "on", "incomplete"})
  public String mode;

  @Param({"0"})
  public int resourceDelayMicros;

  @Param({""})
  public String omitJars;

  private URL[] urls;
  private List<String> names;
  private Map<String, byte[]> corpus;
  private final List<Long> passAllocations = new ArrayList<>();
  private final List<String> lastFailures = new ArrayList<>();
  private URLClassLoader lastLoader;

  @Setup(Level.Trial)
  public void setUp() throws Exception {
    File[] allJars =
        new File(System.getProperty("preload.corpus")).listFiles((d, n) -> n.endsWith(".jar"));
    if (allJars == null || allJars.length == 0) {
      throw new IllegalStateException("no corpus jars; run via the :field-inject:jmh task");
    }
    Arrays.sort(allJars);
    corpus = readCorpus(allJars);

    // cleanly-loading names, from a pass over every jar before anything is enabled
    List<String> shuffled = new ArrayList<>(corpus.keySet());
    Collections.sort(shuffled);
    Collections.shuffle(shuffled, new Random(42));
    names = new ArrayList<>();
    try (URLClassLoader clean = new URLClassLoader(toUrls(allJars), platformLoader())) {
      for (String name : shuffled) {
        try {
          Class.forName(name.replace('/', '.'), false, clean);
          names.add(name);
        } catch (Throwable e) {
          // not cleanly loading
        }
      }
    }

    List<File> jars = new ArrayList<>();
    for (File jar : allJars) {
      if (!omitted(jar.getName())) {
        jars.add(jar);
      }
    }
    urls = toUrls(jars.toArray(new File[0]));

    Instrumentation inst = TestAgent.getInstrumentation();
    switch (mode) {
      case "on":
        FieldInjector.enableFieldInjection(inst, storeMap(), name -> false);
        break;
      case "incomplete":
        // dispatch only, then the transformer without preloading: every define has no context
        FieldInjector.enableFieldInjection(inst);
        // use the copy matching the selected dispatch: the corpus loader can't see the local one
        boolean boot = bootDispatchSelected();
        String keyClass =
            boot
                ? ObjectStoreGlue.KEY_ID.replace('.', '/')
                : "datadog/instrument/fieldinject/KeyWithValue";
        String dispatchClass =
            boot
                ? ObjectStoreGlue.DISPATCH_ID.replace('.', '/')
                : "datadog/instrument/fieldinject/ObjectStoreDispatch";
        InjectableStores stores = InjectableStores.snapshot(storeMap());
        FieldInjectDecider decider = new FieldInjectDecider(stores, name -> false, boot, keyClass);
        FieldInjectPatch patch = new FieldInjectPatch(stores, dispatchClass, keyClass);
        inst.addTransformer(new FieldInjectTransformer(decider, patch), false);
        break;
      default:
        break;
    }
  }

  @Benchmark
  public void pass(Blackhole blackhole) throws IOException {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long threadId = Thread.currentThread().getId();
    long allocatedBefore = threads.getThreadAllocatedBytes(threadId);
    URLClassLoader loader = new SlowResourceLoader(urls, platformLoader(), resourceDelayMicros);
    lastFailures.clear();
    for (String name : names) {
      try {
        blackhole.consume(Class.forName(name.replace('/', '.'), false, loader));
      } catch (Throwable e) {
        lastFailures.add(name);
      }
    }
    passAllocations.add(threads.getThreadAllocatedBytes(threadId) - allocatedBefore);
    lastLoader = loader; // keep the last loader reachable for the histogram
  }

  @TearDown(Level.Trial)
  public void tearDown() throws Exception {
    System.out.println();
    System.out.println("[" + mode + "] classes per pass: " + names.size());
    System.out.println("[" + mode + "] allocated bytes per pass: " + passAllocations);
    System.out.println("[" + mode + "] failed loads in the last pass: " + lastFailures.size());
    if (!omitJars.isEmpty()) {
      reportFailedPreloads();
    }
    if ("incomplete".equals(mode)) {
      for (int i = 0; i < 3; i++) {
        System.gc();
      }
      String histogram =
          (String)
              ManagementFactory.getPlatformMBeanServer()
                  .invoke(
                      new ObjectName("com.sun.management:type=DiagnosticCommand"),
                      "gcClassHistogram",
                      new Object[] {new String[0]},
                      new String[] {String[].class.getName()});
      for (String line : histogram.split("\n")) {
        if (line.contains("FieldInjectDecider$ParentSummary")
            || line.contains("ClassInfoCache$SharedInfo")) {
          System.out.println("[" + mode + "] histogram: " + line.trim());
        }
      }
    }
    if (lastLoader != null) {
      lastLoader.close();
    }
  }

  /**
   * Failed preloads: names whose defines failed because a parent jar was left out. Their walk time
   * is measured offline with a fresh decider, calling the incomplete path directly.
   */
  private void reportFailedPreloads() throws IOException {
    Set<String> failed = new HashSet<>(lastFailures);
    InjectableStores stores = InjectableStores.snapshot(storeMap());
    FieldInjectDecider decider =
        new FieldInjectDecider(
            stores, name -> false, false, "datadog/instrument/fieldinject/KeyWithValue");
    try (URLClassLoader loader = new URLClassLoader(urls, platformLoader())) {
      long start = System.nanoTime();
      for (String name : failed) {
        decider.decideIncomplete(loader, ClassFile.header(corpus.get(name)));
      }
      long walkNanos = System.nanoTime() - start;
      int definedAnyway = 0;
      for (String name : names) {
        if (failed.contains(name)) {
          continue;
        }
        ClassHeader header = ClassFile.header(corpus.get(name));
        boolean parentFailed = failed.contains(header.superName);
        for (String iface : header.interfaces) {
          parentFailed |= failed.contains(iface);
        }
        if (parentFailed) {
          definedAnyway++;
        }
      }
      System.out.println("[" + mode + "] failed defines: " + failed.size());
      System.out.println(
          "[" + mode + "] incomplete-path walk over them: " + walkNanos / 1_000_000.0 + " ms");
      System.out.println("[" + mode + "] defined despite a failed parent: " + definedAnyway);
    }
  }

  private boolean omitted(String jarName) {
    if (omitJars.isEmpty()) {
      return false;
    }
    for (String prefix : omitJars.split(",")) {
      if (jarName.startsWith(prefix.trim())) {
        return true;
      }
    }
    return false;
  }

  private static boolean bootDispatchSelected() {
    try {
      Class.forName(ObjectStoreGlue.DISPATCH_ID, false, null);
      return true;
    } catch (Throwable e) {
      return false;
    }
  }

  static Map<String, Set<String>> storeMap() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    for (String keyType : KEY_TYPES) {
      stores.put(keyType, Collections.singleton("bench.Value"));
    }
    return stores;
  }

  static ClassLoader platformLoader() {
    return ClassLoader.getSystemClassLoader().getParent();
  }

  private static URL[] toUrls(File[] jars) throws IOException {
    URL[] urls = new URL[jars.length];
    for (int i = 0; i < jars.length; i++) {
      urls[i] = jars[i].toURI().toURL();
    }
    return urls;
  }

  private static Map<String, byte[]> readCorpus(File[] jars) throws IOException {
    Map<String, byte[]> corpus = new LinkedHashMap<>();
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
              ByteArrayOutputStream out = new ByteArrayOutputStream();
              byte[] buf = new byte[8192];
              for (int n; (n = in.read(buf)) >= 0; ) {
                out.write(buf, 0, n);
              }
              corpus.put(name, out.toByteArray());
            }
          }
        }
      }
    }
    return corpus;
  }

  /** Resource lookups take {@code delayMicros} longer; class loading stays fast. */
  static final class SlowResourceLoader extends URLClassLoader {
    private final long delayNanos;

    SlowResourceLoader(URL[] urls, ClassLoader parent, int delayMicros) {
      super(urls, parent);
      this.delayNanos = delayMicros * 1_000L;
    }

    @Override
    public URL findResource(String name) {
      if (delayNanos > 0) {
        long until = System.nanoTime() + delayNanos;
        while (System.nanoTime() < until) {
          // spin: a sleep is far too coarse for microsecond delays
        }
      }
      return super.findResource(name);
    }
  }
}
