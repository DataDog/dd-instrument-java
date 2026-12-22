package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.clazz;
import static datadog.instrument.fieldinject.HierarchyFixtures.iface;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.fieldinject.HierarchyFixtures.FixtureLoader;
import datadog.instrument.testing.TestAgent;
import datadog.instrument.utils.JVM;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Injection preserves the default serialVersionUID. Own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED")
class SerialVersionUIDTest {

  static final String PKG = "fixture/uid/";
  static final String K = PKG + "K";
  static final String SERIALIZABLE = "java/io/Serializable";

  /** Copies defined before enable: never transformed, so they show the un-instrumented UIDs. */
  static FixtureLoader plain;

  static Map<String, byte[]> fixtures() {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    bytecode.put(K, iface(K));
    bytecode.put(PKG + "Ser", withMembers(PKG + "Ser", null, K, SERIALIZABLE));
    bytecode.put(PKG + "WithUid", withMembers(PKG + "WithUid", 42L, K, SERIALIZABLE));
    bytecode.put(PKG + "NonSer", withMembers(PKG + "NonSer", null, K));
    bytecode.put(PKG + "SerOnly", withMembers(PKG + "SerOnly", null, SERIALIZABLE));
    bytecode.put(PKG + "unr/P", clazz(PKG + "unr/P", "java/lang/Object", SERIALIZABLE));
    bytecode.put(PKG + "unr/C", clazz(PKG + "unr/C", PKG + "unr/P", K));
    bytecode.put(PKG + "E", enumClass(PKG + "E", K));
    if (JVM.atLeastJava(16)) {
      bytecode.put(PKG + "R", recordClass(PKG + "R", K, SERIALIZABLE));
    }
    return bytecode;
  }

  @BeforeAll
  static void enable() throws Exception {
    plain = new FixtureLoader(fixtures());
    for (String name : plain.bytecode.keySet()) {
      plain.loadClass(name.replace('/', '.'));
    }

    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("fixture.uid.K", Collections.singleton("fixture.uid.V"));
    stores.put("java.io.Serializable", Collections.singleton("fixture.uid.V"));
    // Serializable is a key type: keep injection to the fixtures
    FieldInjector.enableFieldInjection(
        TestAgent.getInstrumentation(), stores, name -> !name.startsWith(PKG));
  }

  static long plainUid(String name) throws ClassNotFoundException {
    return ObjectStreamClass.lookup(plain.loadClass(name.replace('/', '.'))).getSerialVersionUID();
  }

  static boolean injected(Class<?> type) {
    for (Field field : type.getDeclaredFields()) {
      if (field.getName().startsWith("__datadogStore$")) {
        return true;
      }
    }
    return false;
  }

  static void assertNoUidField(Class<?> type) {
    assertThrows(NoSuchFieldException.class, () -> type.getDeclaredField("serialVersionUID"));
  }

  @Test
  void defaultUidUnchangedByInjection() throws Exception {
    Class<?> type = new FixtureLoader(fixtures()).loadClass("fixture.uid.Ser");
    assertTrue(injected(type));
    assertEquals(plainUid(PKG + "Ser"), ObjectStreamClass.lookup(type).getSerialVersionUID());
    Field uid = type.getDeclaredField("serialVersionUID");
    assertTrue(Modifier.isStatic(uid.getModifiers()) && Modifier.isFinal(uid.getModifiers()));
  }

  @Test
  void explicitUidUntouched() throws Exception {
    Class<?> type = new FixtureLoader(fixtures()).loadClass("fixture.uid.WithUid");
    assertTrue(injected(type));
    assertEquals(42L, ObjectStreamClass.lookup(type).getSerialVersionUID());
  }

  @Test
  void nonSerializableGetsNoUid() throws Exception {
    Class<?> type = new FixtureLoader(fixtures()).loadClass("fixture.uid.NonSer");
    assertTrue(injected(type));
    assertNoUidField(type);
  }

  @Test
  void unreadableSerializableParentPreservesUid() throws Throwable {
    // the loader serves no class-files for P or C: both are defined directly, without a context
    FixtureLoader loader = new FixtureLoader(Collections.singletonMap(K, iface(K)));
    Map<String, byte[]> bytecode = fixtures();
    DefineWithoutContext.define(loader, bytecode.get(PKG + "unr/P"));
    Class<?> type = DefineWithoutContext.define(loader, bytecode.get(PKG + "unr/C"));

    assertTrue(injected(type));
    assertTrue(
        type.getInterfaces()[type.getInterfaces().length - 1].getName().endsWith("$Detached"));
    assertEquals(plainUid(PKG + "unr/C"), ObjectStreamClass.lookup(type).getSerialVersionUID());
  }

  @Test
  void enumGetsNoUid() throws Exception {
    Class<?> type = new FixtureLoader(fixtures()).loadClass("fixture.uid.E");
    assertTrue(type.isEnum());
    assertTrue(injected(type));
    assertNoUidField(type);
    assertEquals(0L, ObjectStreamClass.lookup(type).getSerialVersionUID());
  }

  @Test
  void serializableKeyTypePreservesUid() throws Exception {
    Class<?> type = new FixtureLoader(fixtures()).loadClass("fixture.uid.SerOnly");
    assertTrue(injected(type), "Serializable is itself a key type");
    assertEquals(plainUid(PKG + "SerOnly"), ObjectStreamClass.lookup(type).getSerialVersionUID());
  }

  @Test
  void recordKeepsZeroUid() throws Exception {
    assumeTrue(JVM.atLeastJava(16));
    Class<?> type = new FixtureLoader(fixtures()).loadClass("fixture.uid.R");
    assertTrue(injected(type));
    assertNoUidField(type);
    assertEquals(0L, ObjectStreamClass.lookup(type).getSerialVersionUID());

    // round-trip through an un-instrumented copy
    Object record = type.getConstructor(int.class).newInstance(7);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(record);
    }
    Class<?> plainType = plain.loadClass("fixture.uid.R");
    Object copy;
    try (ObjectInputStream in = new PlainInput(new ByteArrayInputStream(bytes.toByteArray()))) {
      copy = in.readObject();
    }
    assertEquals(plainType, copy.getClass());
    assertFalse(injected(copy.getClass()));
    assertEquals(7, plainType.getMethod("x").invoke(copy));
  }

  /** Resolves stream classes against the un-instrumented copies. */
  static final class PlainInput extends ObjectInputStream {
    PlainInput(InputStream in) throws IOException {
      super(in);
    }

    @Override
    protected Class<?> resolveClass(ObjectStreamClass desc)
        throws IOException, ClassNotFoundException {
      return Class.forName(desc.getName(), false, plain);
    }
  }

  /** A public class with an instance field, a method, and optionally an explicit UID. */
  static byte[] withMembers(String name, @Nullable Long uid, String... interfaces) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(V1_8, ACC_PUBLIC | ACC_SUPER, name, null, "java/lang/Object", interfaces);
    cw.visitField(ACC_PRIVATE, "count", "I", null, null).visitEnd();
    if (uid != null) {
      cw.visitField(ACC_PRIVATE | ACC_STATIC | ACC_FINAL, "serialVersionUID", "J", null, uid)
          .visitEnd();
    }
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "count", "()I", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(GETFIELD, name, "count", "I");
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** {@code enum E implements ... { A }} without the synthetic helpers javac adds. */
  static byte[] enumClass(String name, String... interfaces) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        V1_8,
        ACC_PUBLIC | ACC_FINAL | ACC_SUPER | ACC_ENUM,
        name,
        null,
        "java/lang/Enum",
        interfaces);
    String descriptor = "L" + name + ";";
    cw.visitField(ACC_PUBLIC | ACC_STATIC | ACC_FINAL | ACC_ENUM, "A", descriptor, null, null)
        .visitEnd();
    MethodVisitor mv = cw.visitMethod(ACC_PRIVATE, "<init>", "(Ljava/lang/String;I)V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitVarInsn(ALOAD, 1);
    mv.visitVarInsn(ILOAD, 2);
    mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Enum", "<init>", "(Ljava/lang/String;I)V", false);
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null);
    mv.visitCode();
    mv.visitTypeInsn(NEW, name);
    mv.visitInsn(DUP);
    mv.visitLdcInsn("A");
    mv.visitInsn(ICONST_0);
    mv.visitMethodInsn(INVOKESPECIAL, name, "<init>", "(Ljava/lang/String;I)V", false);
    mv.visitFieldInsn(PUTSTATIC, name, "A", descriptor);
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** {@code record R(int x) implements ...} with simple equals/hashCode/toString. */
  static byte[] recordClass(String name, String... interfaces) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
    cw.visit(V16, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, name, null, "java/lang/Record", interfaces);
    cw.visitRecordComponent("x", "I", null).visitEnd();
    cw.visitField(ACC_PRIVATE | ACC_FINAL, "x", "I", null, null).visitEnd();
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "(I)V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Record", "<init>", "()V", false);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitVarInsn(ILOAD, 1);
    mv.visitFieldInsn(PUTFIELD, name, "x", "I");
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "x", "()I", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(GETFIELD, name, "x", "I");
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "hashCode", "()I", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(GETFIELD, name, "x", "I");
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "equals", "(Ljava/lang/Object;)Z", null, null);
    mv.visitCode();
    org.objectweb.asm.Label notSame = new org.objectweb.asm.Label();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitVarInsn(ALOAD, 1);
    mv.visitJumpInsn(IF_ACMPNE, notSame);
    mv.visitInsn(ICONST_1);
    mv.visitInsn(IRETURN);
    mv.visitLabel(notSame);
    mv.visitInsn(ICONST_0);
    mv.visitInsn(IRETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    mv = cw.visitMethod(ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null);
    mv.visitCode();
    mv.visitLdcInsn("R");
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }
}
