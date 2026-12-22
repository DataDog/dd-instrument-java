package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.clazz;
import static datadog.instrument.fieldinject.HierarchyFixtures.iface;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.fieldinject.HierarchyFixtures.FixtureLoader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Enabling with an empty store map leaves preloading off; runs in its own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED")
class EmptyStoresPreloadTest {

  @BeforeAll
  static void enable() {
    FieldInjector.enableFieldInjection(
        TestAgent.getInstrumentation(), Collections.emptyMap(), name -> false);
  }

  @Test
  void emptyStoresDoesNotEnablePreloading() throws Exception {
    Map<String, Boolean> sawContext = new ConcurrentHashMap<>();
    ClassFileTransformer recorder =
        new ClassFileTransformer() {
          @Override
          @Nullable
          public byte[] transform(
              @Nullable ClassLoader loader,
              @Nullable String className,
              @Nullable Class<?> classBeingRedefined,
              @Nullable ProtectionDomain protectionDomain,
              byte[] bytecode) {
            if (className != null && className.startsWith("fixture/empty/")) {
              sawContext.put(className, ClassDefinitionContext.take(loader, className) != null);
            }
            return null;
          }
        };
    Instrumentation inst = TestAgent.getInstrumentation();
    inst.addTransformer(recorder, false);
    try {
      Map<String, byte[]> bytecode = new LinkedHashMap<>();
      bytecode.put("fixture/empty/K", iface("fixture/empty/K"));
      bytecode.put(
          "fixture/empty/C", clazz("fixture/empty/C", "java/lang/Object", "fixture/empty/K"));
      new FixtureLoader(bytecode).loadClass("fixture.empty.C");
    } finally {
      inst.removeTransformer(recorder);
    }
    assertTrue(sawContext.containsKey("fixture/empty/C"), "fixture was transformed");
    assertTrue(!sawContext.get("fixture/empty/C"), "no hook ran, so no context");
  }
}
