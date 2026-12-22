package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.type;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.testing.TestAgent;
import datadog.instrument.utils.JVM;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Field;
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

class SerialVersionUIDTest {
  private static final Map<String, byte[]> originals = new LinkedHashMap<>();
  private static final Map<String, Class<?>> baselineTypes = new HashMap<>();
  private static final Map<String, Long> expectedUids = new HashMap<>();

  @BeforeAll
  static void enable() throws Exception {
    originals.put("uid/Default", serializable("uid/Default", false));
    originals.put("uid/Explicit", serializable("uid/Explicit", true));
    originals.put(
        "uid/Plain", type("uid/Plain", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    originals.put(
        "uid/SerialKey",
        type("uid/SerialKey", ACC_PUBLIC, "java/lang/Object", "java/io/Serializable"));
    originals.put(
        "uid/unknown/Parent",
        type("uid/unknown/Parent", ACC_PUBLIC, "java/lang/Object", "java/io/Serializable"));
    originals.put(
        "uid/unknown/Child",
        type("uid/unknown/Child", ACC_PUBLIC, "uid/unknown/Parent", "java/lang/Runnable"));
    originals.put("uid/Enum", enumType());
    if (JVM.atLeastJava(16)) {
      originals.put("uid/Record", recordType());
    }
    HierarchyFixtures.Loader baseline = HierarchyFixtures.loader(originals);
    for (String name : originals.keySet()) {
      Class<?> type = baseline.loadClass(name.replace('/', '.'));
      baselineTypes.put(type.getName(), type);
      ObjectStreamClass descriptor = ObjectStreamClass.lookup(type);
      if (descriptor != null) {
        expectedUids.put(type.getName(), descriptor.getSerialVersionUID());
      }
    }
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put(Runnable.class.getName(), Collections.singleton(String.class.getName()));
    stores.put(Serializable.class.getName(), Collections.singleton(Object.class.getName()));
    FieldInjector.enableFieldInjection(TestAgent.getInstrumentation(), stores, n -> false);
  }

  @Test
  void defaultUidUnchangedByInjection() throws Exception {
    Class<?> type = injected("uid.Default");
    assertPreserved(type);
    assertThat(type.getDeclaredField("serialVersionUID").getModifiers())
        .isEqualTo(ACC_STATIC | ACC_FINAL);
    Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put(key, "injected state");
    ObjectStore<Serializable, Object> serial = ObjectStore.of(Serializable.class, Object.class);
    serial.put((Serializable) key, new Object());
    assertThat(store.get(key)).isEqualTo("injected state");
    assertThat(readUninstrumented(key).getClass()).isSameAs(baselineTypes.get(type.getName()));
    long uid = ObjectStreamClass.lookup(type).getSerialVersionUID();
    TestAgent.getInstrumentation()
        .redefineClasses(new ClassDefinition(type, originals.get("uid/Default")));
    assertThat(ObjectStreamClass.lookup(type).getSerialVersionUID()).isEqualTo(uid);
    assertThat(store.get(key)).isEqualTo("injected state");
  }

  @Test
  void explicitUidUntouched() throws Exception {
    Class<?> type = injected("uid.Explicit");
    assertPreserved(type);
    Field uid = type.getDeclaredField("serialVersionUID");
    assertThat(uid.getModifiers()).isEqualTo(ACC_PRIVATE | ACC_STATIC | ACC_FINAL);
    uid.setAccessible(true);
    assertThat(uid.getLong(null)).isEqualTo(123456789L);
  }

  @Test
  void nonSerializableGetsNoUid() throws Exception {
    Class<?> type = injected("uid.Plain");
    assertThat(type.getDeclaredFields())
        .extracting(Field::getName)
        .containsExactly("__datadogStore$0");
    assertThat(ObjectStreamClass.lookup(type)).isNull();
  }

  @Test
  void unreadableSerializableParentPreservesUid() throws Exception {
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    DefineWithoutContext.define(loader, originals.get("uid/unknown/Parent"));
    Class<?> child = DefineWithoutContext.define(loader, originals.get("uid/unknown/Child"));
    assertPreserved(child);
    assertThat(child.getInterfaces())
        .extracting(Class::getName)
        .contains("java.lang.$Datadog$KeyWithValue$Detached");
    assertThat(loader.resourceReads.get("uid/unknown/Parent.class")).isEqualTo(1);
    Runnable key = (Runnable) child.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put(key, "detached");
    assertThat(store.get(key)).isEqualTo("detached");
    assertThat(readUninstrumented(key).getClass()).isSameAs(baselineTypes.get(child.getName()));
  }

  @Test
  void enumGetsNoUid() throws Exception {
    Class<?> type = injected("uid.Enum");
    assertThat(type.getDeclaredFields())
        .extracting(Field::getName)
        .doesNotContain("serialVersionUID");
    assertThat(ObjectStreamClass.lookup(type).getSerialVersionUID()).isZero();
    assertThat(type.getInterfaces())
        .extracting(Class::getName)
        .contains("java.lang.$Datadog$KeyWithValue");
  }

  @Test
  void serializableKeyTypePreservesUid() throws Exception {
    Class<?> type = injected("uid.SerialKey");
    assertPreserved(type);
    Serializable key = (Serializable) type.getDeclaredConstructor().newInstance();
    Object value = new Object();
    ObjectStore<Serializable, Object> store = ObjectStore.of(Serializable.class, Object.class);
    store.put(key, value);
    assertThat(store.get(key)).isSameAs(value);
    Field field = type.getDeclaredField("__datadogStore$1");
    field.setAccessible(true);
    assertThat(field.get(key)).isSameAs(value);
  }

  @Test
  void recordKeepsZeroUid() throws Exception {
    assumeTrue(JVM.atLeastJava(16));
    Class<?> type = injected("uid.Record");
    assertThat(ObjectStreamClass.lookup(type).getSerialVersionUID()).isZero();
    assertThat(type.getDeclaredFields())
        .extracting(Field::getName)
        .doesNotContain("serialVersionUID");
    Serializable key = (Serializable) type.getDeclaredConstructor(int.class).newInstance(17);
    ObjectStore<Serializable, Object> store = ObjectStore.of(Serializable.class, Object.class);
    store.put(key, new Object());
    assertThat(store.get(key)).isNotNull();
    Object copy = readUninstrumented(key);
    assertThat(copy.getClass()).isSameAs(baselineTypes.get(type.getName()));
    assertThat(copy.getClass().getMethod("value").invoke(copy)).isEqualTo(17);
  }

  private static Class<?> injected(String name) throws ClassNotFoundException {
    return HierarchyFixtures.loader(originals).loadClass(name);
  }

  private static void assertPreserved(Class<?> type) {
    assertThat(ObjectStreamClass.lookup(type).getSerialVersionUID())
        .isEqualTo(expectedUids.get(type.getName()));
    assertThat(type.getInterfaces())
        .extracting(Class::getName)
        .anyMatch(name -> name.startsWith("java.lang.$Datadog$KeyWithValue"));
  }

  private static Object readUninstrumented(Object key) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
      output.writeObject(key);
    }
    try (ObjectInputStream input =
        new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())) {
          @Override
          protected Class<?> resolveClass(ObjectStreamClass descriptor)
              throws IOException, ClassNotFoundException {
            Class<?> baseline = baselineTypes.get(descriptor.getName());
            return baseline == null ? super.resolveClass(descriptor) : baseline;
          }
        }) {
      return input.readObject();
    }
  }

  private static byte[] serializable(String name, boolean explicit) {
    ClassWriter writer = new ClassWriter(0);
    new ClassReader(
            type(
                name, ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable", "java/io/Serializable"))
        .accept(
            new ClassVisitor(ASM9, writer) {
              @Override
              public void visitEnd() {
                super.visitField(ACC_PUBLIC, "value", "I", null, null).visitEnd();
                super.visitField(
                        ACC_PRIVATE | ACC_TRANSIENT, "ignored", "Ljava/lang/Object;", null, null)
                    .visitEnd();
                if (explicit) {
                  super.visitField(
                          ACC_PRIVATE | ACC_STATIC | ACC_FINAL,
                          "serialVersionUID",
                          "J",
                          null,
                          123456789L)
                      .visitEnd();
                }
                MethodVisitor method = super.visitMethod(ACC_PUBLIC, "value", "()I", null, null);
                method.visitCode();
                method.visitVarInsn(ALOAD, 0);
                method.visitFieldInsn(GETFIELD, name, "value", "I");
                method.visitInsn(IRETURN);
                method.visitMaxs(1, 1);
                method.visitEnd();
                super.visitEnd();
              }
            },
            0);
    return writer.toByteArray();
  }

  private static byte[] enumType() {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(
        V1_8,
        ACC_PUBLIC | ACC_FINAL | ACC_ENUM,
        "uid/Enum",
        null,
        "java/lang/Enum",
        new String[] {"java/lang/Runnable"});
    MethodVisitor init =
        writer.visitMethod(ACC_PRIVATE, "<init>", "(Ljava/lang/String;I)V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitVarInsn(ALOAD, 1);
    init.visitVarInsn(ILOAD, 2);
    init.visitMethodInsn(
        INVOKESPECIAL, "java/lang/Enum", "<init>", "(Ljava/lang/String;I)V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(3, 3);
    init.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  private static byte[] recordType() {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(
        V16,
        ACC_PUBLIC | ACC_FINAL | ACC_RECORD,
        "uid/Record",
        null,
        "java/lang/Record",
        new String[] {"java/io/Serializable"});
    writer.visitRecordComponent("value", "I", null).visitEnd();
    writer.visitField(ACC_PRIVATE | ACC_FINAL, "value", "I", null, null).visitEnd();
    MethodVisitor init = writer.visitMethod(ACC_PUBLIC, "<init>", "(I)V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, "java/lang/Record", "<init>", "()V", false);
    init.visitVarInsn(ALOAD, 0);
    init.visitVarInsn(ILOAD, 1);
    init.visitFieldInsn(PUTFIELD, "uid/Record", "value", "I");
    init.visitInsn(RETURN);
    init.visitMaxs(2, 2);
    init.visitEnd();
    MethodVisitor accessor = writer.visitMethod(ACC_PUBLIC, "value", "()I", null, null);
    accessor.visitCode();
    accessor.visitVarInsn(ALOAD, 0);
    accessor.visitFieldInsn(GETFIELD, "uid/Record", "value", "I");
    accessor.visitInsn(IRETURN);
    accessor.visitMaxs(1, 1);
    accessor.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }
}
