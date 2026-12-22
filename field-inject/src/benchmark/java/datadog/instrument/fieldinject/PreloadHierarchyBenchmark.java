package datadog.instrument.fieldinject;

import static datadog.instrument.glue.ObjectStoreGlue.DISPATCH_ID;
import static datadog.instrument.glue.ObjectStoreGlue.KEY_ID;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classinject.ClassPreloader;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.testing.ClassLoadingCorpus;
import datadog.instrument.testing.TestAgent;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

/**
 * Fresh-process corpus measurements; see field-inject/BENCHMARKS.md for modes and interpretation.
 */
public final class PreloadHierarchyBenchmark {
  private static volatile ClassLoader retained;

  private PreloadHierarchyBenchmark() {}

  public static void main(String[] args) throws Exception {
    if (!Boolean.getBoolean("preload.worker")) {
      fork(args);
      return;
    }
    String mode = args[0];
    if (Boolean.parseBoolean(args[5])) {
      long start = System.nanoTime();
      enable(mode);
      System.out.printf("startup,%s,enable_ms=%.3f%n", mode, (System.nanoTime() - start) / 1e6);
      return;
    }
    ClassLoadingCorpus corpus = ClassLoadingCorpus.read();
    List<String> clean = new ArrayList<>();
    try (URLClassLoader baseline = corpus.newLoader()) {
      for (String name : corpus.names) {
        try {
          Class.forName(name, false, baseline);
          clean.add(name);
        } catch (ClassNotFoundException | LinkageError absent) {
        }
      }
    }
    Object allocationBean = ManagementFactory.getThreadMXBean();
    Method allocated =
        Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", long.class);
    long threadId = Thread.currentThread().getId();
    long enableStart = System.nanoTime();
    enable(mode);
    System.out.printf(
        "enable,%s,ms=%.3f,clean_classes=%d%n",
        mode, (System.nanoTime() - enableStart) / 1e6, clean.size());
    URL[] jars =
        Arrays.stream(corpus.jars)
            .filter(url -> args[4].isEmpty() || !url.getPath().contains(args[4]))
            .toArray(URL[]::new);
    long delay = Long.parseLong(args[1]) * 1000;
    for (int pass = 0; pass < Integer.parseInt(args[3]); pass++) {
      try (SlowLoader loader = loader(jars, delay)) {
        int loaded = 0;
        int failedThenSucceeded = 0;
        long allocatedBefore = (Long) allocated.invoke(allocationBean, threadId);
        long start = System.nanoTime();
        for (String name : clean) {
          try {
            Class.forName(name, false, loader);
            loaded++;
            if (loader.failedPreloads.contains(name.replace('.', '/'))) {
              failedThenSucceeded++;
            }
          } catch (ClassNotFoundException | LinkageError absent) {
          }
        }
        long elapsed = System.nanoTime() - start;
        long bytes = (Long) allocated.invoke(allocationBean, threadId) - allocatedBefore;
        retained = loader;
        System.out.printf(
            "pass,%s,%d,ms=%.3f,bytes=%d,loaded=%d,resource_lookups=%d,"
                + "failed_preloads=%d,failed_then_succeeded=%d,incomplete_ms=%.3f,failed_walk_ms=%.3f%n",
            mode,
            pass,
            elapsed / 1e6,
            bytes,
            loaded,
            loader.lookups,
            loader.failedPreloads.size(),
            failedThenSucceeded,
            loader.incompleteNanos / 1e6,
            loader.failedWalkNanos / 1e6);
      }
    }
    if (Boolean.parseBoolean(args[6])) {
      histogram(mode);
    }
  }

  private static void fork(String[] args) throws Exception {
    for (int i = 0; i < Integer.parseInt(args[2]); i++) {
      List<String> command = new ArrayList<>();
      command.add(new File(System.getProperty("java.home"), "bin/java").getPath());
      for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
        if (!"off".equals(args[0]) || !argument.startsWith("-javaagent:")) {
          command.add(argument);
        }
      }
      command.add("-Dpreload.worker=true");
      command.add("-Dpreload.corpus=" + System.getProperty("preload.corpus"));
      command.add("-cp");
      command.add(System.getProperty("java.class.path"));
      command.add(PreloadHierarchyBenchmark.class.getName());
      Collections.addAll(command, args);
      long start = System.nanoTime();
      Process worker = new ProcessBuilder(command).inheritIO().start();
      try {
        if (worker.waitFor() != 0) {
          throw new IllegalStateException("Benchmark fork failed");
        }
      } finally {
        worker.destroy();
      }
      System.out.printf("fork,%s,%d,wall_ms=%.3f%n", args[0], i, (System.nanoTime() - start) / 1e6);
    }
  }

  private static void enable(String mode) {
    if ("off".equals(mode)) {
      return;
    }
    Instrumentation inst = TestAgent.getInstrumentation();
    if ("empty".equals(mode)) {
      FieldInjector.enableFieldInjection(inst);
      return;
    }
    if ("on".equals(mode)) {
      FieldInjector.enableFieldInjection(inst, stores(), name -> false);
      return;
    }
    if (!"incomplete".equals(mode) && !"probe".equals(mode)) {
      throw new IllegalArgumentException("Mode must be off, empty, on, incomplete or probe");
    }
    // A benchmark-source copy of initial-definition routing provides timings without production
    // flags.
    FieldInjector.enableFieldInjection(inst);
    InjectableStores stores = InjectableStores.snapshot(stores());
    FieldInjectDecider decider =
        new FieldInjectDecider(stores, name -> false, true, KEY_ID.replace('.', '/'));
    FieldInjectPatch patch =
        new FieldInjectPatch(stores, DISPATCH_ID.replace('.', '/'), KEY_ID.replace('.', '/'));
    FieldInjectTransformer.warmUp(decider, patch);
    inst.addTransformer(new ProbeTransformer(decider, patch), false);
    if ("probe".equals(mode)) {
      ClassPreloader.enableClassPreloading(inst, decider);
    }
  }

  private static Map<String, Set<String>> stores() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    for (String name :
        new String[] {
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
        }) {
      stores.put(name, Collections.singleton("java.lang.Object"));
    }
    return stores;
  }

  private static void histogram(String mode) throws Exception {
    for (int i = 0; i < 3; i++) {
      System.gc();
    }
    String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
    Path directory = Paths.get("build/preload-benchmark");
    Files.createDirectories(directory);
    File output = directory.resolve(mode + "-" + pid + ".histogram.txt").toFile();
    Process diagnostic =
        new ProcessBuilder(
                new File(System.getProperty("java.home"), "bin/jcmd").getPath(),
                pid,
                "GC.class_histogram")
            .redirectOutput(output)
            .inheritIO()
            .redirectOutput(output)
            .start();
    try {
      if (diagnostic.waitFor() != 0) {
        throw new IllegalStateException("jcmd failed");
      }
    } finally {
      diagnostic.destroy();
    }
    if (retained == null) {
      throw new AssertionError("Last loader must stay reachable");
    }
    System.out.println("histogram," + output.getAbsolutePath());
  }

  private static SlowLoader loader(URL[] jars, long delay) {
    return new SlowLoader(jars, delay);
  }

  /** Resource lookup is slow while URLClassLoader's internal class-file path stays fast. */
  private static final class SlowLoader extends URLClassLoader {
    private final long delay;
    private int resourceDepth;
    long lookups;
    long incompleteNanos;
    long failedWalkNanos;
    final Set<String> failedPreloads = new HashSet<>();

    SlowLoader(URL[] jars, long delay) {
      super(jars, ClassLoader.getSystemClassLoader().getParent());
      this.delay = delay;
    }

    private void enterResource() {
      if (resourceDepth++ == 0) {
        lookups++;
        if (delay != 0) {
          LockSupport.parkNanos(delay);
        }
      }
    }

    @Override
    public URL getResource(String name) {
      enterResource();
      try {
        return super.getResource(name);
      } finally {
        resourceDepth--;
      }
    }

    @Override
    public URL findResource(String name) {
      enterResource();
      try {
        return super.findResource(name);
      } finally {
        resourceDepth--;
      }
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      enterResource();
      try {
        URL resource = super.getResource(name);
        return resource == null ? null : resource.openStream();
      } catch (IOException absent) {
        return null;
      } finally {
        resourceDepth--;
      }
    }
  }

  private static final class ProbeTransformer implements ClassFileTransformer {
    private final FieldInjectDecider decider;
    private final FieldInjectPatch patch;
    private final FieldInjectTransformer delegate;

    ProbeTransformer(FieldInjectDecider decider, FieldInjectPatch patch) {
      this.decider = decider;
      this.patch = patch;
      this.delegate = new FieldInjectTransformer(decider, patch);
    }

    @Override
    public byte[] transform(
        ClassLoader loader,
        String name,
        Class<?> redefined,
        ProtectionDomain domain,
        byte[] bytes) {
      if (!(loader instanceof SlowLoader) || name == null || redefined != null) {
        return delegate.transform(loader, name, redefined, domain, bytes);
      }
      SlowLoader measured = (SlowLoader) loader;
      ClassDefinitionContext context = ClassDefinitionContext.take(loader, name);
      InjectDecision decision;
      if (context != null && context.complete()) {
        decision = (InjectDecision) context.payload();
        return decision == null
            ? null
            : patch.inject(bytes, context.superName(), context.interfaces(), decision);
      }
      long start = System.nanoTime();
      decision = decider.decideIncomplete(loader, ClassFile.header(bytes));
      long elapsed = System.nanoTime() - start;
      measured.incompleteNanos += elapsed;
      if (context != null) {
        measured.failedPreloads.add(name);
        measured.failedWalkNanos += elapsed;
      }
      return decision == null ? null : patch.inject(bytes, null, null, decision);
    }
  }
}
