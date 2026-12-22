package datadog.instrument;

import static datadog.instrument.asm.Opcodes.*;

import datadog.instrument.asm.ClassWriter;
import datadog.instrument.asm.MethodVisitor;
import datadog.instrument.fieldinject.FieldInjector;
import datadog.instrument.fieldinject.ObjectStore;
import datadog.instrument.testing.TestAgent;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.ObjectStreamClass;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;

/** Functional delivery check using only the shaded artifact and the instrumentation test agent. */
public final class ShadedFieldInjectionTest {
  private ShadedFieldInjectionTest() {}

  public static void main(String[] args) throws Exception {
    byte[] bytes = fixture();
    long originalUid =
        ObjectStreamClass.lookup(new FixtureLoader(bytes).loadClass("shaded.Fixture"))
            .getSerialVersionUID();
    FieldInjector.enableFieldInjection(
        TestAgent.getInstrumentation(),
        Collections.singletonMap(
            Runnable.class.getName(), Collections.singleton(String.class.getName())),
        n -> false);
    Class<?> type = new FixtureLoader(bytes).loadClass("shaded.Fixture");
    Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put(key, "shaded");
    Field field = type.getDeclaredField("__datadogStore$0");
    field.setAccessible(true);
    if (!"shaded".equals(store.get(key))
        || !"shaded".equals(field.get(key))
        || !Modifier.isVolatile(field.getModifiers())
        || !field.isSynthetic()) {
      throw new AssertionError("Shaded jar did not inject a working field");
    }
    if (ObjectStreamClass.lookup(type).getSerialVersionUID() != originalUid) {
      throw new AssertionError("Shaded jar changed serialVersionUID");
    }
    TestAgent.getInstrumentation().retransformClasses(type);
    TestAgent.getInstrumentation().redefineClasses(new ClassDefinition(type, bytes));
    if (!"shaded".equals(store.get(key))) {
      throw new AssertionError("Shaded redefine lost the stored value");
    }
    System.out.println(
        "Shaded jar: field access, UID preservation, retransform and redefine passed");
  }

  private static byte[] fixture() {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(
        V1_8,
        ACC_PUBLIC,
        "shaded/Fixture",
        null,
        "java/lang/Object",
        new String[] {"java/lang/Runnable", "java/io/Serializable"});
    MethodVisitor init = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(1, 1);
    init.visitEnd();
    MethodVisitor run = writer.visitMethod(ACC_PUBLIC, "run", "()V", null, null);
    run.visitCode();
    run.visitInsn(RETURN);
    run.visitMaxs(0, 1);
    run.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  private static final class FixtureLoader extends ClassLoader {
    private final byte[] bytes;

    FixtureLoader(byte[] bytes) {
      this.bytes = bytes;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      if (!"shaded.Fixture".equals(name)) {
        throw new ClassNotFoundException(name);
      }
      return defineClass(name, bytes, 0, bytes.length);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      return "shaded/Fixture.class".equals(name)
          ? new ByteArrayInputStream(bytes)
          : super.getResourceAsStream(name);
    }
  }
}
