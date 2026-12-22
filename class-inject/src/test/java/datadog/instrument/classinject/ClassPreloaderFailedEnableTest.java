package datadog.instrument.classinject;

import static datadog.instrument.classinject.ClassInjectorTestSupport.sampleClass;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ClassPreloaderFailedEnableTest {
  @Test
  void failedRetransformLeavesNothingInstalled() {
    Instrumentation real = TestAgent.getInstrumentation();
    ClassInjector.enableClassInjection(real);
    List<ClassFileTransformer> added = new ArrayList<>();
    Instrumentation refusing =
        (Instrumentation)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Instrumentation.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("retransformClasses")) {
                    for (Class<?> type : (Class<?>[]) args[0]) {
                      if (type == ClassLoader.class) {
                        throw new UnsupportedOperationException("retransform refused");
                      }
                    }
                  }
                  if (method.getName().equals("addTransformer")) {
                    added.add((ClassFileTransformer) args[0]);
                  }
                  try {
                    return method.invoke(real, args);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
    AtomicInteger failed = new AtomicInteger();
    ClassPreloader.enableClassPreloading(refusing, (l, a, n, s, i) -> failed.incrementAndGet());
    assertThat(added).hasSize(1);
    for (ClassFileTransformer transformer : added) {
      assertThat(real.removeTransformer(transformer)).isFalse();
    }
    failed.set(0); // Warming may call a listener before the hook is installed.
    PreloadTestSupport.Loader loader = PreloadTestSupport.loader();
    loader.define(sampleClass("preload.AfterFailure"));
    assertThat(failed.get()).isZero();
    ClassPreloader.enableClassPreloading(real, RecordingListener.INSTANCE);
    loader.define(sampleClass("preload.AfterRetry"));
    assertThat(RecordingListener.INSTANCE.records(loader))
        .extracting(r -> r.name)
        .containsExactly("preload/AfterRetry");
    assertThat(failed.get()).isZero();
  }
}
