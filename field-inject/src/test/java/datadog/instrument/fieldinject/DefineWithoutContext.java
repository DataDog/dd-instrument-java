package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.*;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

/**
 * Defines classes without going through {@code ClassLoader.defineClass}, so the define hook never
 * runs and transformers see no definition context.
 */
final class DefineWithoutContext {
  private DefineWithoutContext() {}

  /** Loaders that can define a class through their own {@code defineClass}. */
  interface Definer {
    Class<?> defineDirect(String internalName, byte[] bytes);
  }

  private static final AtomicInteger ANCHORS = new AtomicInteger();

  /**
   * Defines the class in the given loader, bypassing {@code ClassLoader.defineClass}.
   *
   * @param loader the target loader; must implement {@link Definer} on 9+
   * @param bytes the class-file
   * @return the defined class
   */
  static Class<?> define(ClassLoader loader, byte[] bytes) throws Throwable {
    String name = new ClassReader(bytes).getClassName();
    try {
      if (isJava9Plus()) {
        // anchor a lookup in the target package, then define the class next to it
        String pkg = name.substring(0, name.lastIndexOf('/'));
        String anchorName = pkg + "/$Anchor" + ANCHORS.incrementAndGet();
        Class<?> anchor = ((Definer) loader).defineDirect(anchorName, anchor(anchorName));
        Method privateLookupIn =
            MethodHandles.class.getMethod(
                "privateLookupIn", Class.class, MethodHandles.Lookup.class);
        Object lookup = privateLookupIn.invoke(null, anchor, MethodHandles.lookup());
        Method defineClass = MethodHandles.Lookup.class.getMethod("defineClass", byte[].class);
        return (Class<?>) defineClass.invoke(lookup, (Object) bytes);
      } else {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method defineClass =
            unsafeClass.getMethod(
                "defineClass",
                String.class,
                byte[].class,
                int.class,
                int.class,
                ClassLoader.class,
                java.security.ProtectionDomain.class);
        return (Class<?>)
            defineClass.invoke(
                unsafe, name.replace('/', '.'), bytes, 0, bytes.length, loader, null);
      }
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  private static boolean isJava9Plus() {
    return !System.getProperty("java.specification.version").startsWith("1.");
  }

  private static byte[] anchor(String name) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(V1_8, ACC_PUBLIC | ACC_SUPER, name, null, "java/lang/Object", null);
    cw.visitEnd();
    return cw.toByteArray();
  }
}
