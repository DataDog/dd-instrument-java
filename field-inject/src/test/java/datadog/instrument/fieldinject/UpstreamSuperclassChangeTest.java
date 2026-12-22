package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.type;
import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

class UpstreamSuperclassChangeTest {
  private static ClassFileTransformer earlier;

  @BeforeAll
  static void enable() {
    earlier =
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader l, String name, Class<?> c, ProtectionDomain d, byte[] b) {
            if (!"upstream/Child".equals(name)) {
              return null;
            }
            ClassReader reader = new ClassReader(b);
            ClassWriter writer = new ClassWriter(reader, 0);
            reader.accept(
                new ClassVisitor(ASM9, writer) {
                  @Override
                  public void visit(
                      int v, int a, String n, String s, String parent, String[] interfaces) {
                    super.visit(v, a, n, s, "upstream/Replacement", interfaces);
                  }

                  @Override
                  public MethodVisitor visitMethod(
                      int a, String n, String d, String s, String[] e) {
                    return new MethodVisitor(ASM9, super.visitMethod(a, n, d, s, e)) {
                      @Override
                      public void visitMethodInsn(
                          int op, String owner, String method, String desc, boolean i) {
                        super.visitMethodInsn(
                            op,
                            owner.equals("upstream/Root") ? "upstream/Replacement" : owner,
                            method,
                            desc,
                            i);
                      }
                    };
                  }
                },
                0);
            return writer.toByteArray();
          }
        };
    TestAgent.getInstrumentation().addTransformer(earlier, false);
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("java.lang.Runnable", Collections.singleton("java.lang.String"));
    stores.put("java.lang.AutoCloseable", Collections.singleton("java.lang.Object"));
    FieldInjector.enableFieldInjection(TestAgent.getInstrumentation(), stores, n -> false);
  }

  @Test
  void upstreamSuperclassChangeSkipsInjection() throws Exception {
    try {
      Map<String, byte[]> classes = new HashMap<>();
      classes.put(
          "upstream/Root",
          type("upstream/Root", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
      classes.put(
          "upstream/Replacement", type("upstream/Replacement", ACC_PUBLIC, "java/lang/Object"));
      classes.put(
          "upstream/Child",
          type("upstream/Child", ACC_PUBLIC, "upstream/Root", "java/lang/AutoCloseable"));
      Class<?> child = HierarchyFixtures.loader(classes).loadClass("upstream.Child");
      assertThat(child.getSuperclass().getName()).isEqualTo("upstream.Replacement");
      assertThat(child.getInterfaces()).containsExactly(AutoCloseable.class);
      assertThat(child.getDeclaredFields()).isEmpty();
      AutoCloseable key = (AutoCloseable) child.getDeclaredConstructor().newInstance();
      ObjectStore<AutoCloseable, Object> store = ObjectStore.of(AutoCloseable.class, Object.class);
      store.put(key, "weak");
      assertThat(store.get(key)).isEqualTo("weak");
    } finally {
      TestAgent.getInstrumentation().removeTransformer(earlier);
    }
  }
}
