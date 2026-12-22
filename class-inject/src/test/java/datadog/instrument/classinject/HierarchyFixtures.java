package datadog.instrument.classinject;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Generates families of related classes in memory. */
final class HierarchyFixtures {
  private HierarchyFixtures() {}

  /** A generated family: bytecode and in-family parents, both keyed by internal name. */
  static final class Family {
    final Map<String, byte[]> bytecode = new LinkedHashMap<>();
    final Map<String, List<String>> parents = new LinkedHashMap<>();

    void add(String name, String superName, String[] interfaces, int access, byte[] bytes) {
      bytecode.put(name, bytes);
      List<String> inFamily = new ArrayList<>();
      if (superName != null) {
        inFamily.add(superName);
      }
      inFamily.addAll(Arrays.asList(interfaces));
      inFamily.retainAll(bytecode.keySet());
      parents.put(name, inFamily);
    }

    /** Dotted class names in shuffled order. */
    List<String> shuffledNames(long seed) {
      List<String> names = new ArrayList<>();
      for (String name : bytecode.keySet()) {
        names.add(name.replace('/', '.'));
      }
      Collections.shuffle(names, new Random(seed));
      return names;
    }
  }

  /**
   * Generates {@code count} classes and interfaces: class chains up to depth 5, interfaces with
   * super-interfaces, classes implementing interfaces.
   */
  static Family family(String pkg, int count, long seed) {
    Random random = new Random(seed);
    Family family = new Family();
    List<String> classes = new ArrayList<>();
    List<Integer> depths = new ArrayList<>();
    List<String> interfaces = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String name = pkg + "/T" + i;
      if (random.nextInt(10) < 3) {
        String[] supers = pick(random, interfaces);
        family.add(name, "java/lang/Object", supers, ACC_INTERFACE, iface(name, supers));
        interfaces.add(name);
      } else {
        String superName = "java/lang/Object";
        int depth = 1;
        if (!classes.isEmpty() && random.nextInt(10) < 7) {
          int s = random.nextInt(classes.size());
          if (depths.get(s) < 5) {
            superName = classes.get(s);
            depth = depths.get(s) + 1;
          }
        }
        String[] impl = pick(random, interfaces);
        family.add(name, superName, impl, 0, clazz(name, superName, impl));
        classes.add(name);
        depths.add(depth);
      }
    }
    return family;
  }

  private static String[] pick(Random random, List<String> from) {
    int n = from.isEmpty() ? 0 : random.nextInt(3);
    List<String> picked = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      String candidate = from.get(random.nextInt(from.size()));
      if (!picked.contains(candidate)) {
        picked.add(candidate);
      }
    }
    return picked.toArray(new String[0]);
  }

  static byte[] clazz(String name, String superName, String... interfaces) {
    return clazz(V1_8, name, superName, null, interfaces);
  }

  /** A public class with a default constructor; a non-null flag is set by its initializer. */
  static byte[] clazz(
      int version, String name, String superName, @Nullable String initFlag, String... interfaces) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(version, ACC_PUBLIC, name, null, superName, interfaces);
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false);
    mv.visitInsn(RETURN);
    mv.visitMaxs(1, 1);
    mv.visitEnd();
    if (initFlag != null) {
      mv = cw.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null);
      mv.visitCode();
      mv.visitLdcInsn(initFlag);
      mv.visitLdcInsn("initialized");
      mv.visitMethodInsn(
          INVOKESTATIC,
          "java/lang/System",
          "setProperty",
          "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
          false);
      mv.visitInsn(POP);
      mv.visitInsn(RETURN);
      mv.visitMaxs(2, 0);
      mv.visitEnd();
    }
    cw.visitEnd();
    return cw.toByteArray();
  }

  static byte[] iface(String name, String... interfaces) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(
        V1_8,
        ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT,
        name,
        null,
        "java/lang/Object",
        interfaces);
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** Loads classes from an in-memory map; not parallel-capable. */
  static class MapLoader extends ClassLoader {
    private final Map<String, byte[]> bytecode;

    MapLoader(Map<String, byte[]> bytecode) {
      super(MapLoader.class.getClassLoader());
      this.bytecode = bytecode;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      byte[] bytes = bytecode.get(name.replace('.', '/'));
      if (bytes == null) {
        throw new ClassNotFoundException(name);
      }
      return defineClass(name, bytes, 0, bytes.length);
    }
  }
}
