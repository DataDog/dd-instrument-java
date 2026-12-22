package datadog.instrument.classinject;

import static datadog.instrument.classinject.ClassInjectorTestSupport.sampleClass;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.testing.TestAgent;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClassPreloaderLifecycleTest {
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
  void enableIsIdempotentAndPatchesBothOverloads() {
    AtomicInteger later = new AtomicInteger();
    PreloadTestSupport.enable();
    ClassPreloader.enableClassPreloading(
        TestAgent.getInstrumentation(), (l, a, n, s, i) -> later.incrementAndGet());
    PreloadTestSupport.Loader loader = PreloadTestSupport.loader();
    loader.define(sampleClass("preload.Array"));
    byte[] bytes = sampleClass("preload.Direct");
    ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length);
    direct.put(bytes);
    ((Buffer) direct).flip();
    loader.define(direct);
    loader.define(ByteBuffer.wrap(sampleClass("preload.Heap")));
    assertThat(RecordingListener.INSTANCE.records(loader))
        .extracting(r -> r.name)
        .containsExactly("preload/Array", "preload/Direct", "preload/Heap");
    assertThat(later.get()).isZero();
  }

  @Test
  void patchSurvivesLaterRetransform() throws Exception {
    TestAgent.getInstrumentation().retransformClasses(ClassLoader.class);
    PreloadTestSupport.Loader loader = PreloadTestSupport.loader();
    loader.define(sampleClass("preload.Repatched"));
    assertThat(RecordingListener.INSTANCE.records(loader))
        .extracting(r -> r.name)
        .containsExactly("preload/Repatched");
  }
}
