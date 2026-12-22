package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class EmptyStoresPreloadTest {
  @Test
  void emptyStoresDoesNotEnablePreloadingAndFirstSuccessWins() throws Exception {
    FieldInjector.enableFieldInjection(TestAgent.getInstrumentation());
    FieldInjector.enableFieldInjection(
        TestAgent.getInstrumentation(),
        Collections.singletonMap("java.lang.Runnable", Collections.singleton("java.lang.String")),
        n -> false);
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    AtomicReference<ClassDefinitionContext> context = new AtomicReference<>();
    ClassFileTransformer observer =
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader l, String n, Class<?> c, ProtectionDomain d, byte[] b) {
            if (l == loader) {
              context.set(ClassDefinitionContext.take(l, n));
            }
            return null;
          }
        };
    TestAgent.getInstrumentation().addTransformer(observer);
    try {
      byte[] bytes =
          HierarchyFixtures.type(
              "empty/Fixture", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable");
      Class<?> fixture = loader.define(bytes, 0, bytes.length);
      assertThat(context.get()).isNull();
      assertThat(fixture.getInterfaces()).containsExactly(Runnable.class);
      Object key = new Object();
      ObjectStore<Object, String> store = ObjectStore.of(Object.class, String.class);
      store.put(key, "value");
      assertThat(store.get(key)).isEqualTo("value");
    } finally {
      TestAgent.getInstrumentation().removeTransformer(observer);
    }
  }
}
