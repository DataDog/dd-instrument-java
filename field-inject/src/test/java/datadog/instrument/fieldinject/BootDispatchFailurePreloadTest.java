package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.clazz;
import static datadog.instrument.fieldinject.HierarchyFixtures.iface;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_SUPER;
import static org.objectweb.asm.Opcodes.ASM9;
import static org.objectweb.asm.Opcodes.V1_8;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.fieldinject.HierarchyFixtures.FixtureLoader;
import datadog.instrument.glue.ObjectStoreGlue;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Boot dispatch fails, so local dispatch is selected; preloading still works. Own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED")
class BootDispatchFailurePreloadTest {

  static final String LOCAL_KEY = "datadog.instrument.fieldinject.KeyWithValue";
  static final String LOCAL_DISPATCH = "datadog/instrument/fieldinject/ObjectStoreDispatch";
  static final String BOOT_DISPATCH = ObjectStoreGlue.DISPATCH_ID.replace('.', '/');

  @BeforeAll
  static void enable() {
    Instrumentation inst = TestAgent.getInstrumentation();
    // occupy the boot dispatch name with a stub that has no initialize method
    ClassInjector.enableClassInjection(inst);
    ClassWriter cw = new ClassWriter(0);
    cw.visit(V1_8, ACC_PUBLIC | ACC_SUPER, BOOT_DISPATCH, null, "java/lang/Object", null);
    cw.visitEnd();
    ClassInjector.injectBootClasses(
        Collections.singletonMap(ObjectStoreGlue.DISPATCH_ID, cw.toByteArray()));

    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("fixture.boot.K", Collections.singleton("fixture.boot.V"));
    FieldInjector.enableFieldInjection(inst, stores, name -> false);
  }

  @Test
  void bootDispatchFailureStillEnablesPreloading() throws Exception {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    bytecode.put("fixture/boot/K", iface("fixture/boot/K"));
    bytecode.put("fixture/boot/P", clazz("fixture/boot/P", "java/lang/Object", "fixture/boot/K"));
    bytecode.put("fixture/boot/C", clazz("fixture/boot/C", "fixture/boot/P"));
    Class<?> c = new FixtureLoader(bytecode).loadClass("fixture.boot.C");
    Class<?> p = c.getSuperclass();

    List<Class<?>> markers = Arrays.asList(p.getInterfaces());
    Class<?> localKey = Class.forName(LOCAL_KEY);
    assertTrue(markers.contains(localKey), "decided in the hook, marked with the local copy");
    for (Class<?> marker : markers) {
      assertFalse(marker.getName().endsWith("$Detached"), marker.getName());
      assertFalse(marker.getName().startsWith("java.lang."), marker.getName());
    }
    assertFalse(Arrays.asList(c.getInterfaces()).contains(localKey), "only the top class");

    // ObjectStore was redirected to the local dispatch
    Set<String> owners = new ConcurrentSkipListSet<>();
    ClassFileTransformer probe =
        new ClassFileTransformer() {
          @Override
          @Nullable
          public byte[] transform(
              @Nullable ClassLoader loader,
              @Nullable String className,
              @Nullable Class<?> classBeingRedefined,
              @Nullable ProtectionDomain protectionDomain,
              byte[] bytes) {
            if (classBeingRedefined == ObjectStore.class) {
              new ClassReader(bytes)
                  .accept(
                      new ClassVisitor(ASM9) {
                        @Override
                        public MethodVisitor visitMethod(
                            int access, String name, String desc, String sig, String[] ex) {
                          return new MethodVisitor(ASM9) {
                            @Override
                            public void visitMethodInsn(
                                int op, String owner, String n, String d, boolean itf) {
                              owners.add(owner);
                            }
                          };
                        }
                      },
                      0);
            }
            return null;
          }
        };
    Instrumentation inst = TestAgent.getInstrumentation();
    inst.addTransformer(probe, true);
    try {
      inst.retransformClasses(ObjectStore.class);
    } finally {
      inst.removeTransformer(probe);
    }
    assertTrue(owners.contains(LOCAL_DISPATCH), owners::toString);
    assertFalse(owners.contains(BOOT_DISPATCH), owners::toString);
  }
}
