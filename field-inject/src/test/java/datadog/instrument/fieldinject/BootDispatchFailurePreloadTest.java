package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.glue.ObjectStoreGlue;
import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;

class BootDispatchFailurePreloadTest {
  @BeforeAll
  static void enable() {
    ClassInjector.enableClassInjection(TestAgent.getInstrumentation());
    ClassInjector.injectBootClass(
        ObjectStoreGlue.DISPATCH_ID,
        HierarchyFixtures.type(
            ObjectStoreGlue.DISPATCH_ID.replace('.', '/'), ACC_PUBLIC, "java/lang/Object"));
    FieldInjector.enableFieldInjection(
        TestAgent.getInstrumentation(),
        Collections.singletonMap("java.lang.Runnable", Collections.singleton("java.lang.String")),
        n -> false);
  }

  @Test
  void bootDispatchFailureStillEnablesPreloadingWithLocalMarker() throws Exception {
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    byte[] bytes =
        HierarchyFixtures.type(
            "local/Fixture", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable");
    Class<?> fixture = loader.define(bytes, 0, bytes.length);
    assertThat(fixture.getInterfaces())
        .extracting(Class::getName)
        .containsExactly("java.lang.Runnable", "datadog.instrument.fieldinject.KeyWithValue");
    Set<String> dispatches = new HashSet<>();
    ClassFileTransformer observer =
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader l, String n, Class<?> c, ProtectionDomain d, byte[] b) {
            if (c == ObjectStore.class) {
              new ClassReader(b)
                  .accept(
                      new ClassVisitor(ASM9) {
                        @Override
                        public MethodVisitor visitMethod(
                            int a, String name, String desc, String s, String[] e) {
                          return new MethodVisitor(ASM9) {
                            @Override
                            public void visitMethodInsn(
                                int op, String owner, String method, String descriptor, boolean i) {
                              if (owner.endsWith("ObjectStoreDispatch")) {
                                dispatches.add(owner);
                              }
                            }
                          };
                        }
                      },
                      0);
            }
            return null;
          }
        };
    TestAgent.getInstrumentation().addTransformer(observer, true);
    try {
      TestAgent.getInstrumentation().retransformClasses(ObjectStore.class);
    } finally {
      TestAgent.getInstrumentation().removeTransformer(observer);
    }
    assertThat(dispatches).containsExactly("datadog/instrument/fieldinject/ObjectStoreDispatch");
    Object key = new Object();
    ObjectStore<Object, String> store = ObjectStore.of(Object.class, String.class);
    store.put(key, "value");
    assertThat(store.get(key)).isEqualTo("value");
  }
}
