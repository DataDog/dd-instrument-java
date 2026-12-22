package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DispatchRedirectFailureTest {
  @Test
  void failedRedirectInstallsNoFieldInjectionAndCanRetry() throws Exception {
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
                      if (type == ObjectStore.class) {
                        throw new UnsupportedOperationException("redirect refused");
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
    Map<String, Set<String>> stores =
        Collections.singletonMap("java.lang.Runnable", Collections.singleton("java.lang.String"));
    FieldInjector.enableFieldInjection(refusing, stores, n -> false);
    assertThat(added).hasSize(1);
    assertThat(added.get(0)).isInstanceOf(FieldInjector.DispatchTransformer.class);
    assertThat(real.removeTransformer(added.get(0))).isFalse();

    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        "redirect/Parent",
        HierarchyFixtures.type(
            "redirect/Parent", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    classes.put(
        "redirect/Child", HierarchyFixtures.type("redirect/Child", ACC_PUBLIC, "redirect/Parent"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    Class<?> parent = loader.loadClass("redirect.Parent");
    assertThat(parent.getInterfaces()).containsExactly(Runnable.class);
    assertThat(ClassDefinitionContext.take(loader, "redirect/Parent")).isNull();
    FieldInjector.enableFieldInjection(real, stores, n -> false);
    Class<?> child = loader.loadClass("redirect.Child");
    assertThat(child.getInterfaces())
        .extracting(Class::getName)
        .containsExactly("java.lang.$Datadog$KeyWithValue");
  }
}
