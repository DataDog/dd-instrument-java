package datadog.instrument.fieldinject;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.glue.Glue;
import datadog.instrument.glue.ObjectStoreGlue;
import datadog.instrument.testing.TestAgent;
import java.lang.invoke.MethodHandles;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;

final class ObjectStoreDispatchTestSupport {
  private static final String DISPATCH_NAME = ObjectStoreGlue.DISPATCH_ID;
  private static final AtomicInteger NEXT_ID = new AtomicInteger();

  static final Class<?> BOOT_KEY_WITH_VALUE;
  static final Class<?> BOOT_DISPATCH;

  static {
    ClassInjector.enableClassInjection(TestAgent.getInstrumentation());
    BOOT_KEY_WITH_VALUE =
        ClassInjector.injectBootClass(
            ObjectStoreGlue.KEY_ID, Glue.unpackBytecode(ObjectStoreGlue.KEY));
    BOOT_DISPATCH =
        ClassInjector.injectBootClass(DISPATCH_NAME, Glue.unpackBytecode(ObjectStoreGlue.DISPATCH));
  }

  private ObjectStoreDispatchTestSupport() {}

  static void initialize(Class<?> dispatch) throws Exception {
    initialize(dispatch, MethodHandles.lookup().in(GlobalObjectStore.class));
  }

  static void initialize(Class<?> dispatch, MethodHandles.Lookup lookup) throws Exception {
    dispatch.getMethod("initialize", MethodHandles.Lookup.class).invoke(null, lookup);
  }

  /** Isolates first-binding and failed-linkage state without relying on test execution order. */
  static Class<?> newBootstrapDispatch() {
    String name = DISPATCH_NAME + "$Test" + NEXT_ID.incrementAndGet();
    ClassWriter cw = new ClassWriter(0);
    new ClassReader(Glue.unpackBytecode(ObjectStoreGlue.DISPATCH))
        .accept(
            new ClassRemapper(
                new ClassVisitor(Opcodes.ASM9, cw) {
                  @Override
                  public FieldVisitor visitField(
                      int access, String field, String descriptor, String signature, Object value) {
                    // Let tests invalidate bootstrap without affecting already linked call sites.
                    if (field.equals("globalLookup")) {
                      access = (access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PUBLIC;
                    }
                    return super.visitField(access, field, descriptor, signature, value);
                  }
                },
                new SimpleRemapper(
                    Opcodes.ASM9, DISPATCH_NAME.replace('.', '/'), name.replace('.', '/'))),
            0);
    return ClassInjector.injectBootClass(name, cw.toByteArray());
  }
}
