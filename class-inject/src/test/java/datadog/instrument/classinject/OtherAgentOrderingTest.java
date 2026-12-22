package datadog.instrument.classinject;

import static datadog.instrument.classinject.HierarchyFixtures.type;
import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;

import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OtherAgentOrderingTest {
  @BeforeAll
  static void enable() {
    PreloadTestSupport.enable();
  }

  @Test
  void defineNestedInOtherAgentTransformer() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    for (String name : new String[] {"otheragent/Outer", "otheragent/Inner"}) {
      classes.put(name, type(name, ACC_PUBLIC, "java/lang/Object"));
    }
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    Map<String, ClassDefinitionContext> contexts = new HashMap<>();
    ClassFileTransformer observer =
        PreloadOrderingTest.capture(
            loader, (name, bytes) -> contexts.put(name, ClassDefinitionContext.take(loader, name)));
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Class<?> otherAgent = Class.forName("datadog.instrument.classinject.otheragent.OtherAgent");
    Method setCallback = otherAgent.getMethod("setCallback", Runnable.class);
    setCallback.invoke(
        null,
        (Runnable)
            () -> {
              try {
                loader.loadClass("otheragent.Inner");
              } catch (Throwable t) {
                failure.set(t);
              }
            });
    TestAgent.getInstrumentation().addTransformer(observer);
    try {
      loader.loadClass("otheragent.Outer");
      assertThat(failure.get()).isNull();
      assertThat(contexts).containsOnlyKeys("otheragent/Outer", "otheragent/Inner");
      assertThat(contexts.values())
          .allSatisfy(
              c -> {
                assertThat(c).isNotNull();
                assertThat(c.complete()).isTrue();
              });
    } finally {
      TestAgent.getInstrumentation().removeTransformer(observer);
      setCallback.invoke(null, new Object[] {null});
      RecordingListener.INSTANCE.reset();
    }
  }
}
