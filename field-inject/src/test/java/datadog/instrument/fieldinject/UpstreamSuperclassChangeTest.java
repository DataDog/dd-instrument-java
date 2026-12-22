package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.clazz;
import static datadog.instrument.fieldinject.HierarchyFixtures.iface;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.fieldinject.HierarchyFixtures.FixtureLoader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;

/** An earlier transformer changes the superclass, so injection is skipped. Own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED")
class UpstreamSuperclassChangeTest {

  @BeforeAll
  static void enable() throws Exception {
    Instrumentation inst = TestAgent.getInstrumentation();
    // registered before field injection, so it runs ahead of our transformer
    ClassFileTransformer upstream =
        new ClassFileTransformer() {
          @Override
          @Nullable
          public byte[] transform(
              @Nullable ClassLoader loader,
              @Nullable String className,
              @Nullable Class<?> classBeingRedefined,
              @Nullable ProtectionDomain protectionDomain,
              byte[] bytecode) {
            if (!"fixture/up/Child".equals(className)) {
              return null;
            }
            ClassReader reader = new ClassReader(bytecode);
            ClassWriter cw = new ClassWriter(reader, 0);
            reader.accept(
                new ClassRemapper(cw, new SimpleRemapper("fixture/up/Base", "fixture/up/Other")),
                0);
            return cw.toByteArray();
          }
        };
    // warm it, so it doesn't load its own classes mid-transform; their defines would push enough
    // untaken contexts to evict Child's, sending it down the (unverified) incomplete path
    upstream.transform(
        null, "fixture/up/Child", null, null, clazz("fixture/up/Child", "fixture/up/Base"));
    inst.addTransformer(upstream, false);

    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("fixture.up.K", Collections.singleton("fixture.up.V"));
    FieldInjector.enableFieldInjection(inst, stores, name -> false);
  }

  @Test
  void upstreamSuperclassChangeSkipsInjection() throws Exception {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    bytecode.put("fixture/up/K", iface("fixture/up/K"));
    bytecode.put("fixture/up/Base", clazz("fixture/up/Base", "java/lang/Object"));
    bytecode.put("fixture/up/Other", clazz("fixture/up/Other", "java/lang/Object"));
    bytecode.put("fixture/up/Child", clazz("fixture/up/Child", "fixture/up/Base", "fixture/up/K"));
    Class<?> child = new FixtureLoader(bytecode).loadClass("fixture.up.Child");

    assertEquals("fixture.up.Other", child.getSuperclass().getName());
    assertEquals(
        1,
        child.getInterfaces().length,
        () -> "no marker: " + Arrays.toString(child.getInterfaces()));
    for (Field field : child.getDeclaredFields()) {
      assertTrue(!field.getName().startsWith("__datadogStore$"), field.getName());
    }
    for (Method method : child.getDeclaredMethods()) {
      assertTrue(!method.getName().contains("__dd_instrument$"), method.getName());
    }

    Object key = child.getConstructor().newInstance();
    Object value = new Object();
    ObjectStore<Object, Object> store = ObjectStore.of("fixture.up.K", "fixture.up.V");
    store.put(key, value);
    assertSame(value, store.get(key));
  }
}
