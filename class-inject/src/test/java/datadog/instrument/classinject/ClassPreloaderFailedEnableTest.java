package datadog.instrument.classinject;

import static datadog.instrument.classinject.ClassInjectorTestSupport.sampleClass;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.classinject.PreloadTestSupport.TestLoader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** Runs in its own JVM: preloading must fail to enable before anything else enables it. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // test loaders
class ClassPreloaderFailedEnableTest {

  @Test
  void failedRetransformLeavesNothingInstalled() throws Exception {
    Instrumentation inst = TestAgent.getInstrumentation();
    ClassInjector.enableClassInjection(inst);

    List<ClassFileTransformer> added = new CopyOnWriteArrayList<>();
    Instrumentation refusingClassLoaderRetransform =
        (Instrumentation)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Instrumentation.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("addTransformer")) {
                    added.add((ClassFileTransformer) args[0]);
                  }
                  if (method.getName().equals("retransformClasses")
                      && Arrays.asList((Object[]) args[0]).contains(ClassLoader.class)) {
                    throw new UnsupportedOperationException("ClassLoader retransform refused");
                  }
                  try {
                    return method.invoke(inst, args);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });

    RecordingListener first = new RecordingListener();
    first.beforeDefine(null, 0, "warmup", null, new Class<?>[0]);
    first.reset();
    ClassPreloader.enableClassPreloading(refusingClassLoaderRetransform, first);

    assertThat(added).isNotEmpty();
    for (ClassFileTransformer transformer : added) {
      assertThat(inst.removeTransformer(transformer)).isFalse();
    }
    TestLoader loader = new TestLoader();
    loader.define(sampleClass("failed.BeforeRetry"));
    assertThat(first.recordsFor(loader)).isEmpty();

    // a later call may try again, and its listener is then the first successful one
    RecordingListener second = new RecordingListener();
    second.beforeDefine(null, 0, "warmup", null, new Class<?>[0]);
    second.reset();
    ClassPreloader.enableClassPreloading(inst, second);

    loader.define(sampleClass("failed.AfterRetry"));
    assertThat(second.recordsFor(loader))
        .extracting(r -> r.className)
        .containsExactly("failed/AfterRetry");
    assertThat(first.recordsFor(loader)).isEmpty();
  }
}
