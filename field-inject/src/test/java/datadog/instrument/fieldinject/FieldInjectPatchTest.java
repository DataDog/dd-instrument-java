package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.clazz;
import static datadog.instrument.fieldinject.HierarchyFixtures.iface;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.fieldinject.HierarchyFixtures.FixtureLoader;
import datadog.instrument.glue.ObjectStoreGlue;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Injected fields and accessors, end to end through ObjectStore. Own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED")
class FieldInjectPatchTest {

  static final String FIELD_PREFIX = "__datadogStore$";
  static final String GET_ACCESSOR = "$get$__dd_instrument$";
  static final String PUT_ACCESSOR = "$put$__dd_instrument$";

  static Instrumentation inst;
  static Class<?> keyWithValue;

  @BeforeAll
  static void enable() throws Exception {
    inst = TestAgent.getInstrumentation();
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("fixture.patch.K", values("fixture.patch.V1", "fixture.patch.V2"));
    stores.put("fixture.patch.J", values("fixture.patch.V1"));
    stores.put("fixture.patch.L", values("fixture.patch.V1"));
    FieldInjector.enableFieldInjection(inst, stores, name -> false);
    // boot dispatch is selected in this JVM, so injected classes get the boot marker
    keyWithValue = Class.forName(ObjectStoreGlue.KEY_ID, false, null);
  }

  private static Set<String> values(String... names) {
    return new LinkedHashSet<>(Arrays.asList(names));
  }

  /** Key types K, J, L (interfaces) and value types V1, V2, V3 (classes). */
  static FixtureLoader loader() {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    for (String key : Arrays.asList("K", "J", "L")) {
      bytecode.put("fixture/patch/" + key, iface("fixture/patch/" + key));
    }
    for (String value : Arrays.asList("V1", "V2", "V3")) {
      bytecode.put("fixture/patch/" + value, clazz("fixture/patch/" + value, "java/lang/Object"));
    }
    return new FixtureLoader(bytecode);
  }

  static ObjectStore<Object, Object> store(String key, String value) {
    return ObjectStore.of("fixture.patch." + key, "fixture.patch." + value);
  }

  static List<Field> storeFields(Class<?> type) {
    List<Field> fields = new ArrayList<>();
    for (Field field : type.getDeclaredFields()) {
      if (field.getName().startsWith(FIELD_PREFIX)) {
        field.setAccessible(true);
        fields.add(field);
      }
    }
    return fields;
  }

  static Set<String> memberNames(Class<?> type) {
    Set<String> names = new TreeSet<>();
    for (Field field : type.getDeclaredFields()) {
      names.add("field " + field.getName());
    }
    for (Method method : type.getDeclaredMethods()) {
      names.add("method " + method.getName() + Arrays.toString(method.getParameterTypes()));
    }
    return names;
  }

  /** Which injected field of the object holds the value; {@code null} if none does. */
  @Nullable
  static Field fieldHolding(Object target, Class<?> declaring, Object value) throws Exception {
    for (Field field : storeFields(declaring)) {
      if (field.get(target) == value) {
        return field;
      }
    }
    return null;
  }

  @Test
  void getPutUseInjectedFields() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/gp/Root",
        clazz("fixture/patch/gp/Root", "java/lang/Object", "fixture/patch/K"));
    Class<?> root = loader.loadClass("fixture.patch.gp.Root");
    Object key = root.getConstructor().newInstance();
    ObjectStore<Object, Object> store =
        storeOf(loader.loadClass("fixture.patch.K"), loader.loadClass("fixture.patch.V1"));

    Object value = new Object();
    store.put(key, value);
    assertSame(value, store.get(key));

    assertTrue(Arrays.asList(root.getInterfaces()).contains(keyWithValue));
    Field field = fieldHolding(key, root, value);
    assertNotNull(field, "value lives in an injected field");
    int modifiers = field.getModifiers();
    assertTrue(Modifier.isPrivate(modifiers));
    assertTrue(Modifier.isVolatile(modifiers));
    assertTrue(Modifier.isTransient(modifiers));
    assertTrue(field.isSynthetic());
    for (String accessor : Arrays.asList(GET_ACCESSOR, PUT_ACCESSOR)) {
      Method method = accessor(root, accessor);
      assertTrue(Modifier.isPublic(method.getModifiers()), accessor);
      assertTrue(method.isSynthetic(), accessor);
    }
  }

  @SuppressWarnings("unchecked")
  private static ObjectStore<Object, Object> storeOf(Class<?> key, Class<?> value) {
    return (ObjectStore<Object, Object>) (ObjectStore<?, ?>) ObjectStore.of(key, value);
  }

  private static Method accessor(Class<?> type, String name) {
    for (Method method : type.getDeclaredMethods()) {
      if (method.getName().equals(name)) {
        return method;
      }
    }
    throw new AssertionError(type + " has no " + name);
  }

  @Test
  void multipleStoresForSameKeyUseDistinctFields() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/ms/Root",
        clazz("fixture/patch/ms/Root", "java/lang/Object", "fixture/patch/K"));
    Class<?> root = loader.loadClass("fixture.patch.ms.Root");
    Object key = root.getConstructor().newInstance();

    Object one = new Object();
    Object two = new Object();
    store("K", "V1").put(key, one);
    store("K", "V2").put(key, two);
    assertSame(one, store("K", "V1").get(key));
    assertSame(two, store("K", "V2").get(key));

    assertEquals(2, storeFields(root).size());
    Field first = fieldHolding(key, root, one);
    Field second = fieldHolding(key, root, two);
    assertNotNull(first);
    assertNotNull(second);
    assertFalse(first.equals(second));
  }

  @Test
  void inheritedStoreDelegatesToSuper() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/inh/Base",
        clazz("fixture/patch/inh/Base", "java/lang/Object", "fixture/patch/K"));
    loader.bytecode.put(
        "fixture/patch/inh/Sub",
        clazz("fixture/patch/inh/Sub", "fixture/patch/inh/Base", "fixture/patch/J"));
    Class<?> sub = loader.loadClass("fixture.patch.inh.Sub");
    Class<?> base = sub.getSuperclass();
    Object key = sub.getConstructor().newInstance();

    Object inherited = new Object();
    Object own = new Object();
    store("K", "V1").put(key, inherited);
    store("J", "V1").put(key, own);
    assertSame(inherited, store("K", "V1").get(key));
    assertSame(own, store("J", "V1").get(key));

    assertNotNull(fieldHolding(key, base, inherited), "K store lives in Base's field");
    assertNotNull(fieldHolding(key, sub, own), "J store lives in Sub's field");
    assertEquals(1, storeFields(sub).size());
  }

  @Test
  void unknownStoreUsesWeakStore() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/unk/Root",
        clazz("fixture/patch/unk/Root", "java/lang/Object", "fixture/patch/K"));
    Class<?> root = loader.loadClass("fixture.patch.unk.Root");
    Object key = root.getConstructor().newInstance();

    // (J, V1) is indexed, but Root isn't a J: the id reaches Root's accessor default
    Object value = new Object();
    store("J", "V1").put(key, value);
    assertSame(value, store("J", "V1").get(key));
    assertNull(fieldHolding(key, root, value));
  }

  @Test
  void unindexedStoreUsesWeakStore() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/unx/Root",
        clazz("fixture/patch/unx/Root", "java/lang/Object", "fixture/patch/K"));
    Class<?> root = loader.loadClass("fixture.patch.unx.Root");
    Object key = root.getConstructor().newInstance();

    Object indexed = new Object();
    Object unindexed = new Object();
    store("K", "V1").put(key, indexed);
    store("K", "V3").put(key, unindexed); // (K, V3) isn't in the store map
    assertSame(indexed, store("K", "V1").get(key));
    assertSame(unindexed, store("K", "V3").get(key));
    assertNotNull(fieldHolding(key, root, indexed));
    assertNull(fieldHolding(key, root, unindexed));
  }

  @Test
  void retransformKeepsLayout() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/rt/Root",
        clazz("fixture/patch/rt/Root", "java/lang/Object", "fixture/patch/K"));
    Class<?> root = loader.loadClass("fixture.patch.rt.Root");
    Set<String> members = memberNames(root);
    List<Class<?>> interfaces = Arrays.asList(root.getInterfaces());

    inst.retransformClasses(root);

    assertEquals(members, memberNames(root));
    assertEquals(interfaces, Arrays.asList(root.getInterfaces()));
    Object key = root.getConstructor().newInstance();
    Object value = new Object();
    store("K", "V1").put(key, value);
    assertNotNull(fieldHolding(key, root, value));
  }

  @Test
  void redefineReappliesLayout() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/rd/Base",
        clazz("fixture/patch/rd/Base", "java/lang/Object", "fixture/patch/K"));
    loader.bytecode.put(
        "fixture/patch/rd/Sub",
        clazz("fixture/patch/rd/Sub", "fixture/patch/rd/Base", "fixture/patch/J"));
    Class<?> sub = loader.loadClass("fixture.patch.rd.Sub");
    Class<?> base = sub.getSuperclass();
    Set<String> baseMembers = memberNames(base);
    Set<String> subMembers = memberNames(sub);

    inst.redefineClasses(
        new ClassDefinition(base, loader.bytecode.get("fixture/patch/rd/Base")),
        new ClassDefinition(sub, loader.bytecode.get("fixture/patch/rd/Sub")));

    assertEquals(baseMembers, memberNames(base));
    assertEquals(subMembers, memberNames(sub));
    Object key = sub.getConstructor().newInstance();
    Object inherited = new Object();
    Object own = new Object();
    store("K", "V1").put(key, inherited);
    store("J", "V1").put(key, own);
    assertSame(inherited, store("K", "V1").get(key));
    assertSame(own, store("J", "V1").get(key));
    assertNotNull(fieldHolding(key, base, inherited), "Sub still delegates K to Base");
    assertNotNull(fieldHolding(key, sub, own));
  }

  @Test
  void laterInterfaceAdditionDoesNotBreakRedefine() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/later/Root",
        clazz("fixture/patch/later/Root", "java/lang/Object", "fixture/patch/K"));
    loader.bytecode.put(
        "fixture/patch/later/Sub", clazz("fixture/patch/later/Sub", "fixture/patch/later/Root"));

    // a later, retransform-capable transformer adds the key type L to Root
    ClassFileTransformer addsL = addInterface("fixture/patch/later/Root", "fixture/patch/L");
    inst.addTransformer(addsL, true);
    try {
      Class<?> sub = loader.loadClass("fixture.patch.later.Sub");
      Class<?> root = sub.getSuperclass();
      Class<?> l = loader.loadClass("fixture.patch.L");
      assertTrue(l.isAssignableFrom(root));
      assertEquals(2, storeFields(root).size(), "decided before L was added: K's two stores only");
      assertTrue(storeFields(sub).isEmpty(), "replay over-claims L, so Sub declares nothing");

      // L's store isn't backed by a field anywhere, so it falls back to the weak store
      Object key = sub.getConstructor().newInstance();
      Object value = new Object();
      store("L", "V1").put(key, value);
      assertSame(value, store("L", "V1").get(key));

      Set<String> rootMembers = memberNames(root);
      inst.redefineClasses(
          new ClassDefinition(root, loader.bytecode.get("fixture/patch/later/Root")));
      // a decision that counted L would have added a field: a schema change the JVM rejects
      assertEquals(rootMembers, memberNames(root));
      assertSame(value, store("L", "V1").get(key));
    } finally {
      inst.removeTransformer(addsL);
    }
  }

  @Test
  void preVersion50ClassInjects() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/v49/Root",
        clazz(V1_5, "fixture/patch/v49/Root", "java/lang/Object", "fixture/patch/K"));
    Class<?> root = loader.loadClass("fixture.patch.v49.Root");
    Object key = root.getConstructor().newInstance();
    Object value = new Object();
    store("K", "V1").put(key, value);
    assertSame(value, store("K", "V1").get(key));
    assertNotNull(fieldHolding(key, root, value));
  }

  @Test
  void reservedMemberConflictSkipsInjection() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/patch/rsv/WithField",
        withMember("fixture/patch/rsv/WithField", true, "fixture/patch/K"));
    loader.bytecode.put(
        "fixture/patch/rsv/WithMethod",
        withMember("fixture/patch/rsv/WithMethod", false, "fixture/patch/K"));
    loader.bytecode.put(
        "fixture/patch/rsv/WithMarker",
        clazz(
            "fixture/patch/rsv/WithMarker",
            "java/lang/Object",
            "fixture/patch/K",
            ObjectStoreGlue.KEY_ID.replace('.', '/')));

    for (String name : Arrays.asList("WithField", "WithMethod", "WithMarker")) {
      String internalName = "fixture/patch/rsv/" + name;
      Class<?> type = loader.loadClass(internalName.replace('/', '.'));
      ClassReader original = new ClassReader(loader.bytecode.get(internalName));
      assertEquals(
          Arrays.asList(original.getInterfaces()),
          internalNames(type.getInterfaces()),
          name + " gained interfaces");
      assertEquals(originalMembers(original), memberNamesWithoutTypes(type), name);
      if (!name.equals("WithMarker")) {
        Object key = type.getConstructor().newInstance();
        Object value = new Object();
        store("K", "V1").put(key, value);
        assertSame(value, store("K", "V1").get(key), name);
      }
    }
  }

  private static List<String> internalNames(Class<?>[] types) {
    List<String> names = new ArrayList<>();
    for (Class<?> type : types) {
      names.add(type.getName().replace('.', '/'));
    }
    return names;
  }

  private static Set<String> memberNamesWithoutTypes(Class<?> type) {
    Set<String> names = new TreeSet<>();
    for (Field field : type.getDeclaredFields()) {
      names.add("field " + field.getName());
    }
    for (Method method : type.getDeclaredMethods()) {
      names.add("method " + method.getName());
    }
    return names;
  }

  private static Set<String> originalMembers(ClassReader reader) {
    Set<String> names = new TreeSet<>();
    reader.accept(
        new ClassVisitor(ASM9) {
          @Override
          public org.objectweb.asm.FieldVisitor visitField(
              int access, String name, String descriptor, String signature, Object value) {
            names.add("field " + name);
            return null;
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            if (!name.equals("<init>")) {
              names.add("method " + name);
            }
            return null;
          }
        },
        0);
    return names;
  }

  /** A class declaring a reserved field, or a reserved accessor name with another descriptor. */
  static byte[] withMember(String name, boolean field, String... interfaces) {
    ClassReader reader = new ClassReader(clazz(name, "java/lang/Object", interfaces));
    ClassWriter cw = new ClassWriter(reader, 0);
    reader.accept(
        new ClassVisitor(ASM9, cw) {
          @Override
          public void visitEnd() {
            if (field) {
              super.visitField(ACC_PRIVATE, FIELD_PREFIX + "0", "Ljava/lang/Object;", null, null)
                  .visitEnd();
            } else {
              MethodVisitor mv = super.visitMethod(ACC_PUBLIC, GET_ACCESSOR, "()V", null, null);
              mv.visitCode();
              mv.visitInsn(RETURN);
              mv.visitMaxs(0, 1);
              mv.visitEnd();
            }
            super.visitEnd();
          }
        },
        0);
    return cw.toByteArray();
  }

  /** Adds an interface to the named class, at definition and on every retransform/redefine. */
  static ClassFileTransformer addInterface(String target, String extra) {
    return new ClassFileTransformer() {
      @Override
      @Nullable
      public byte[] transform(
          @Nullable ClassLoader loader,
          @Nullable String className,
          @Nullable Class<?> classBeingRedefined,
          @Nullable ProtectionDomain protectionDomain,
          byte[] bytecode) {
        if (!target.equals(className)) {
          return null;
        }
        ClassReader reader = new ClassReader(bytecode);
        ClassWriter cw = new ClassWriter(reader, 0);
        reader.accept(
            new ClassVisitor(ASM9, cw) {
              @Override
              public void visit(
                  int version,
                  int access,
                  String name,
                  String signature,
                  String superName,
                  String[] interfaces) {
                String[] more = Arrays.copyOf(interfaces, interfaces.length + 1);
                more[interfaces.length] = extra;
                super.visit(version, access, name, signature, superName, more);
              }
            },
            0);
        return cw.toByteArray();
      }
    };
  }
}
