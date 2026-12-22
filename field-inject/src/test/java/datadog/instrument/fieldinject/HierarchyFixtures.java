package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.*;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Generates related classes in memory (adapted from class-inject's test fixtures). */
final class HierarchyFixtures {
  private HierarchyFixtures() {}

  /** A generated family of classes and interfaces, keyed by internal name. */
  static final class Family {
    final Map<String, byte[]> bytecode = new LinkedHashMap<>();
    final List<String> classes = new ArrayList<>();
    final List<String> interfaces = new ArrayList<>();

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
    List<Integer> depths = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String name = pkg + "/T" + i;
      if (random.nextInt(10) < 3) {
        String[] supers = pick(random, family.interfaces);
        family.bytecode.put(name, iface(name, supers));
        family.interfaces.add(name);
      } else {
        String superName = "java/lang/Object";
        int depth = 1;
        if (!family.classes.isEmpty() && random.nextInt(10) < 7) {
          int s = random.nextInt(family.classes.size());
          if (depths.get(s) < 5) {
            superName = family.classes.get(s);
            depth = depths.get(s) + 1;
          }
        }
        String[] impl = pick(random, family.interfaces);
        family.bytecode.put(name, clazz(name, superName, impl));
        family.classes.add(name);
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

  /** A public class with a default constructor. */
  static byte[] clazz(String name, String superName, String... interfaces) {
    return clazz(V1_8, name, superName, interfaces);
  }

  /** A public class with a default constructor, for the given class-file version. */
  static byte[] clazz(int version, String name, String superName, String... interfaces) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(version, ACC_PUBLIC | ACC_SUPER, name, null, superName, interfaces);
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false);
    mv.visitInsn(RETURN);
    mv.visitMaxs(1, 1);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** A public interface. */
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

  /**
   * Loads classes from an in-memory map through {@code ClassLoader.defineClass}, and serves the
   * same bytes as class-file resources. Names in {@link #resourceOnly} can't be loaded as classes.
   * Not parallel-capable.
   */
  static class FixtureLoader extends ClassLoader implements DefineWithoutContext.Definer {
    final Map<String, byte[]> bytecode = new ConcurrentHashMap<>();
    final Set<String> resourceOnly = Collections.newSetFromMap(new ConcurrentHashMap<>());
    final Map<String, AtomicInteger> resourceReads = new ConcurrentHashMap<>();

    FixtureLoader(Map<String, byte[]> bytecode) {
      this(FixtureLoader.class.getClassLoader(), bytecode);
    }

    FixtureLoader(ClassLoader parent, Map<String, byte[]> bytecode) {
      super(parent);
      this.bytecode.putAll(bytecode);
    }

    FixtureLoader resourceOnly(String... names) {
      Collections.addAll(resourceOnly, names);
      return this;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      String internalName = name.replace('.', '/');
      byte[] bytes = bytecode.get(internalName);
      if (bytes == null || resourceOnly.contains(internalName)) {
        throw new ClassNotFoundException(name);
      }
      return defineClass(name, bytes, 0, bytes.length);
    }

    /** Defines the named class again; a duplicate definition fails with {@link LinkageError}. */
    Class<?> defineAgain(String internalName) {
      byte[] bytes = bytecode.get(internalName);
      return defineClass(internalName.replace('/', '.'), bytes, 0, bytes.length);
    }

    @Override
    public Class<?> defineDirect(String internalName, byte[] bytes) {
      return defineClass(internalName.replace('/', '.'), bytes, 0, bytes.length);
    }

    @Override
    @Nullable
    public InputStream getResourceAsStream(String name) {
      if (name.endsWith(".class")) {
        String internalName = name.substring(0, name.length() - ".class".length());
        byte[] bytes = bytecode.get(internalName);
        if (bytes != null) {
          resourceReads.computeIfAbsent(internalName, k -> new AtomicInteger()).incrementAndGet();
          return new ByteArrayInputStream(bytes);
        }
      }
      return super.getResourceAsStream(name);
    }

    int reads(String internalName) {
      AtomicInteger count = resourceReads.get(internalName);
      return count != null ? count.get() : 0;
    }
  }
}
