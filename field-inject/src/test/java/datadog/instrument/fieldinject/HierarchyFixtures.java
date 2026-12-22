package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.*;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

final class HierarchyFixtures {
  private HierarchyFixtures() {}

  static Map<String, byte[]> family(String prefix) {
    Map<String, byte[]> classes = new LinkedHashMap<>();
    for (int i = 0; i < 40; i++) {
      String iface = prefix + "/I" + i;
      classes.put(
          iface,
          type(
              iface,
              ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE,
              "java/lang/Object",
              i % 5 == 0 ? new String[0] : new String[] {prefix + "/I" + (i - 1)}));
      for (int j = 0; j < 4; j++) {
        String name = prefix + "/C" + i + "_" + j;
        classes.put(
            name,
            type(
                name,
                ACC_PUBLIC,
                j == 0 ? "java/lang/Object" : prefix + "/C" + i + "_" + (j - 1),
                iface));
      }
    }
    return classes;
  }

  static byte[] type(String name, int access, String parent, String... interfaces) {
    return type(name, access, parent, null, interfaces);
  }

  static byte[] type(
      String name,
      int access,
      String parent,
      @Nullable String initializedProperty,
      String[] interfaces) {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(V1_8, access, name, null, parent, interfaces);
    if ((access & ACC_INTERFACE) == 0) {
      MethodVisitor method = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
      method.visitCode();
      method.visitVarInsn(ALOAD, 0);
      method.visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false);
      method.visitInsn(RETURN);
      method.visitMaxs(1, 1);
      method.visitEnd();
    }
    if (initializedProperty != null) {
      MethodVisitor method = writer.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null);
      method.visitCode();
      method.visitLdcInsn(initializedProperty);
      method.visitLdcInsn("initialized");
      method.visitMethodInsn(
          INVOKESTATIC,
          "java/lang/System",
          "setProperty",
          "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
          false);
      method.visitInsn(POP);
      method.visitInsn(RETURN);
      method.visitMaxs(2, 0);
      method.visitEnd();
    }
    writer.visitEnd();
    return writer.toByteArray();
  }

  @SuppressFBWarnings(
      value = "DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED",
      justification = "Test fixtures deliberately use the caller's protection domain.")
  static Loader loader(Map<String, byte[]> classes) {
    return new Loader(classes);
  }

  // Deliberately not parallel-capable: concurrent loads use the loader's one monitor.
  static class Loader extends ClassLoader {
    private final Map<String, byte[]> classes;
    final Map<String, Integer> resourceReads = new HashMap<>();
    private String failOnce;

    Loader(Map<String, byte[]> classes) {
      this.classes = classes;
    }

    void failNext(String name) {
      failOnce = name;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      if (name.equals(failOnce)) {
        failOnce = null;
        throw new ClassNotFoundException(name);
      }
      byte[] bytes = classes.get(name.replace('.', '/'));
      if (bytes == null) {
        throw new ClassNotFoundException(name);
      }
      return defineClass(name, bytes, 0, bytes.length);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      Integer count = resourceReads.get(name);
      resourceReads.put(name, count == null ? 1 : count + 1);
      byte[] bytes =
          name.endsWith(".class") ? classes.get(name.substring(0, name.length() - 6)) : null;
      return bytes == null ? super.getResourceAsStream(name) : new ByteArrayInputStream(bytes);
    }

    Class<?> define(byte[] bytes, int offset, int length) {
      String name = new ClassReader(bytes, offset, length).getClassName().replace('/', '.');
      return defineClass(name, bytes, offset, length);
    }
  }
}
