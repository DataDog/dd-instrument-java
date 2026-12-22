package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.ACC_PUBLIC;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.utils.JVM;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;

final class DefineWithoutContext {
  private static final AtomicInteger anchors = new AtomicInteger();

  private DefineWithoutContext() {}

  static Class<?> define(ClassLoader loader, byte[] bytes) throws Exception {
    try {
      String name = new ClassReader(bytes).getClassName();
      if (JVM.atLeastJava(9)) {
        String anchorName =
            name.substring(0, name.lastIndexOf('/') + 1)
                + "LookupAnchor"
                + anchors.incrementAndGet();
        Class<?> anchor =
            ClassInjector.injectClass(
                anchorName.replace('/', '.'),
                HierarchyFixtures.type(anchorName, ACC_PUBLIC, "java/lang/Object"),
                loader);
        Object lookup =
            MethodHandles.class
                .getMethod("privateLookupIn", Class.class, MethodHandles.Lookup.class)
                .invoke(null, anchor, MethodHandles.lookup());
        return (Class<?>)
            MethodHandles.Lookup.class.getMethod("defineClass", byte[].class).invoke(lookup, bytes);
      }
      Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
      Field singleton = unsafeClass.getDeclaredField("theUnsafe");
      singleton.setAccessible(true);
      return (Class<?>)
          unsafeClass
              .getMethod(
                  "defineClass",
                  String.class,
                  byte[].class,
                  int.class,
                  int.class,
                  ClassLoader.class,
                  ProtectionDomain.class)
              .invoke(
                  singleton.get(null),
                  name.replace('/', '.'),
                  bytes,
                  0,
                  bytes.length,
                  loader,
                  null);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof Error) {
        throw (Error) cause;
      }
      if (cause instanceof Exception) {
        throw (Exception) cause;
      }
      throw new AssertionError(cause);
    }
  }
}
