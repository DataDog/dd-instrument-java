package datadog.instrument.classinject;

import static datadog.instrument.classinject.ClassInjectorTestSupport.sampleClass;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.classinject.PreloadTestSupport.TestLoader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // test loaders
class ClassPreloaderLifecycleTest {

  @BeforeAll
  static void enablePreloading() {
    PreloadTestSupport.enable();
  }

  @AfterEach
  void reset() {
    RecordingListener.INSTANCE.reset();
  }

  @Test
  void enableIsIdempotentAndPatchesBothOverloads() throws Exception {
    RecordingListener second = new RecordingListener();
    ClassPreloader.enableClassPreloading(
        TestAgent.getInstrumentation(), RecordingListener.INSTANCE);
    ClassPreloader.enableClassPreloading(TestAgent.getInstrumentation(), second);

    TestLoader loader = new TestLoader();
    loader.define(sampleClass("lifecycle.ViaBytes"));

    byte[] bytes = sampleClass("lifecycle.ViaDirectBuffer");
    loader.define(PreloadTestSupport.directBuffer(bytes));

    loader.define(ByteBuffer.wrap(sampleClass("lifecycle.ViaHeapBuffer")));

    assertThat(RecordingListener.INSTANCE.recordsFor(loader))
        .extracting(r -> r.className)
        .containsExactly(
            "lifecycle/ViaBytes", "lifecycle/ViaDirectBuffer", "lifecycle/ViaHeapBuffer");
    assertThat(second.recordsFor(loader)).isEmpty();
  }

  @Test
  void patchSurvivesLaterRetransform() throws Exception {
    TestAgent.getInstrumentation().retransformClasses(ClassLoader.class);

    TestLoader loader = new TestLoader();
    loader.define(sampleClass("lifecycle.AfterRetransform"));

    assertThat(RecordingListener.INSTANCE.recordsFor(loader))
        .extracting(r -> r.className)
        .containsExactly("lifecycle/AfterRetransform");
  }
}
