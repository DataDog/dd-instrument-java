package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.type;
import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

class FieldInjectPatchTest {
  private static Map<String, Set<String>> index;

  @BeforeAll
  static void enable() {
    index = new LinkedHashMap<>();
    index.put(
        Runnable.class.getName(),
        new LinkedHashSet<>(Arrays.asList(String.class.getName(), Integer.class.getName())));
    index.put(AutoCloseable.class.getName(), Collections.singleton(Object.class.getName()));
    index.put(Future.class.getName(), Collections.singleton(Boolean.class.getName()));
    FieldInjector.enableFieldInjection(TestAgent.getInstrumentation(), index, n -> false);
  }

  @Test
  void getPutUseInjectedFields() throws Exception {
    Class<?> type = family("patch/own").loadClass("patch.own.Root");
    Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put(key, "value");
    assertThat(store.get(key)).isEqualTo("value");
    Field field = type.getDeclaredField("__datadogStore$0");
    field.setAccessible(true);
    assertThat(field.get(key)).isEqualTo("value");
    assertThat(Modifier.isPrivate(field.getModifiers())).isTrue();
    assertThat(Modifier.isVolatile(field.getModifiers())).isTrue();
    assertThat(Modifier.isTransient(field.getModifiers())).isTrue();
    assertThat(field.isSynthetic()).isTrue();
    for (Method method : type.getDeclaredMethods()) {
      assertThat(Modifier.isPublic(method.getModifiers())).isTrue();
      assertThat(method.isSynthetic()).isTrue();
    }
    assertThat(type.getDeclaredMethods()).hasSize(2);
  }

  @Test
  void multipleStoresForSameKeyUseDistinctFields() throws Exception {
    Class<?> type = family("patch/multiple").loadClass("patch.multiple.Root");
    Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> strings = ObjectStore.of(Runnable.class, String.class);
    ObjectStore<Runnable, Integer> integers = ObjectStore.of(Runnable.class, Integer.class);
    strings.put(key, "first");
    integers.put(key, 42);
    assertThat(strings.get(key)).isEqualTo("first");
    assertThat(integers.get(key)).isEqualTo(42);
    assertThat(field(type, key, 0)).isEqualTo("first");
    assertThat(field(type, key, 1)).isEqualTo(42);
    assertThat(type.getDeclaredFields()).hasSize(2);
  }

  @Test
  void inheritedStoreDelegatesToSuper() throws Exception {
    Class<?> type = family("patch/delegate").loadClass("patch.delegate.Both");
    Object key = type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> strings = ObjectStore.of(Runnable.class, String.class);
    ObjectStore<AutoCloseable, Object> closeables =
        ObjectStore.of(AutoCloseable.class, Object.class);
    Object own = new Object();
    strings.put((Runnable) key, "inherited");
    closeables.put((AutoCloseable) key, own);
    assertThat(strings.get((Runnable) key)).isEqualTo("inherited");
    assertThat(closeables.get((AutoCloseable) key)).isSameAs(own);
    assertThat(field(type.getSuperclass(), key, 0)).isEqualTo("inherited");
    assertThat(field(type, key, 2)).isSameAs(own);
    assertThat(type.getDeclaredFields())
        .extracting(Field::getName)
        .containsExactly("__datadogStore$2");
  }

  @Test
  void unknownStoreUsesWeakStore() throws Exception {
    Class<?> type = family("patch/unknown").loadClass("patch.unknown.Both");
    Object key = type.getDeclaredConstructor().newInstance();
    ObjectStore<Object, Long> store = ObjectStore.of(Object.class, Long.class);
    store.put(key, 9L);
    assertThat(store.get(key)).isEqualTo(9L);
    assertThat(
            GlobalObjectStore.get(
                key, ObjectStoreIds.objectStoreId(Object.class.getName(), Long.class.getName())))
        .isEqualTo(9L);
  }

  @Test
  void unindexedStoreUsesWeakStore() throws Exception {
    Class<?> type = family("patch/unindexed").loadClass("patch.unindexed.Root");
    Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, Double> unindexed = ObjectStore.of(Runnable.class, Double.class);
    ObjectStore<Runnable, String> indexed = ObjectStore.of(Runnable.class, String.class);
    unindexed.put(key, 1.25);
    indexed.put(key, "field");
    assertThat(unindexed.get(key)).isEqualTo(1.25);
    assertThat(
            GlobalObjectStore.get(
                key,
                ObjectStoreIds.objectStoreId(Runnable.class.getName(), Double.class.getName())))
        .isEqualTo(1.25);
    assertThat(field(type, key, 0)).isEqualTo("field");
    assertThat(field(type, key, 1)).isNull();
    assertThat(type.getDeclaredFields()).hasSize(2);
  }

  @Test
  void retransformKeepsLayout() throws Exception {
    Class<?> type = family("patch/retransform").loadClass("patch.retransform.Both");
    List<String> before = layout(type);
    TestAgent.getInstrumentation().retransformClasses(type);
    assertThat(layout(type)).isEqualTo(before);
    Object key = type.getDeclaredConstructor().newInstance();
    ObjectStore<AutoCloseable, Object> store = ObjectStore.of(AutoCloseable.class, Object.class);
    store.put((AutoCloseable) key, "after");
    assertThat(store.get((AutoCloseable) key)).isEqualTo("after");
  }

  @Test
  void redefineReappliesLayout() throws Exception {
    Map<String, byte[]> classes = classes("patch/redefine");
    Class<?> both = HierarchyFixtures.loader(classes).loadClass("patch.redefine.Both");
    Class<?> root = both.getSuperclass();
    List<String> rootBefore = layout(root);
    List<String> bothBefore = layout(both);
    TestAgent.getInstrumentation()
        .redefineClasses(
            new ClassDefinition(root, classes.get("patch/redefine/Root")),
            new ClassDefinition(both, classes.get("patch/redefine/Both")));
    assertThat(layout(root)).isEqualTo(rootBefore);
    assertThat(layout(both)).isEqualTo(bothBefore);
    Object key = both.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put((Runnable) key, "redefined");
    assertThat(store.get((Runnable) key)).isEqualTo("redefined");
  }

  @Test
  void detachedFieldsRoundTripAndRedefine() throws Exception {
    Map<String, byte[]> classes = classes("patch/detached");
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    byte[] original = type("patch/detached/Child", ACC_PUBLIC, "patch/detached/Root");
    Class<?> child = DefineWithoutContext.define(loader, original);
    assertThat(child.getInterfaces())
        .extracting(Class::getName)
        .containsExactly("java.lang.$Datadog$KeyWithValue$Detached");
    Runnable key = (Runnable) child.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put(key, "detached");
    assertThat(field(child, key, 0)).isEqualTo("detached");
    assertThat(field(child.getSuperclass(), key, 0)).isNull();
    List<String> before = layout(child);
    TestAgent.getInstrumentation().redefineClasses(new ClassDefinition(child, original));
    assertThat(layout(child)).isEqualTo(before);
    assertThat(store.get(key)).isEqualTo("detached");
  }

  @Test
  void laterInterfaceAdditionDoesNotBreakRedefine() throws Exception {
    String prefix = "patch/later";
    Map<String, byte[]> classes = classes(prefix);
    ClassFileTransformer later =
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader l, String name, Class<?> c, ProtectionDomain d, byte[] b) {
            if (!(prefix + "/Root").equals(name)) {
              return null;
            }
            ClassReader reader = new ClassReader(b);
            ClassWriter writer = new ClassWriter(reader, 0);
            reader.accept(
                new ClassVisitor(ASM9, writer) {
                  @Override
                  public void visit(
                      int v, int a, String n, String s, String parent, String[] interfaces) {
                    String[] extended = Arrays.copyOf(interfaces, interfaces.length + 1);
                    extended[interfaces.length] = "java/util/concurrent/Future";
                    super.visit(v, a, n, s, parent, extended);
                  }
                },
                0);
            return writer.toByteArray();
          }
        };
    TestAgent.getInstrumentation().addTransformer(later, true);
    try {
      HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
      Class<?> root = loader.loadClass("patch.later.Root");
      FieldInjectDecider inspector =
          new FieldInjectDecider(
              InjectableStores.snapshot(index),
              n -> false,
              true,
              "java/lang/$Datadog$KeyWithValue");
      assertThat(FieldInjectDecider.has(inspector.coverage(root), 3)).isTrue();
      assertThat(root.getDeclaredFields()).hasSize(2);
      Class<?> both = loader.loadClass("patch.later.Both");
      Future<?> key = (Future<?>) both.getDeclaredConstructor().newInstance();
      ObjectStore<Future, Boolean> store = ObjectStore.of(Future.class, Boolean.class);
      store.put(key, true);
      assertThat(store.get(key)).isTrue();
      assertThat(both.getDeclaredFields())
          .extracting(Field::getName)
          .containsExactly("__datadogStore$2");
      List<String> before = layout(root);
      TestAgent.getInstrumentation()
          .redefineClasses(new ClassDefinition(root, classes.get(prefix + "/Root")));
      assertThat(layout(root)).isEqualTo(before);
      assertThat(store.get(key)).isTrue();
    } finally {
      TestAgent.getInstrumentation().removeTransformer(later);
    }
  }

  @Test
  void preVersion50ClassInjects() throws Exception {
    byte[] original =
        type("patch/old/Fixture", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable");
    ClassWriter writer = new ClassWriter(0);
    new ClassReader(original)
        .accept(
            new ClassVisitor(ASM9, writer) {
              @Override
              public void visit(
                  int version,
                  int access,
                  String name,
                  String signature,
                  String parent,
                  String[] interfaces) {
                super.visit(V1_5, access, name, signature, parent, interfaces);
              }
            },
            0);
    byte[] bytes = writer.toByteArray();
    Class<?> type = HierarchyFixtures.loader(Collections.emptyMap()).define(bytes, 0, bytes.length);
    Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
    ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
    store.put(key, "old");
    assertThat(store.get(key)).isEqualTo("old");
    assertThat(field(type, key, 0)).isEqualTo("old");
  }

  @Test
  void reservedMemberConflictSkipsInjection() throws Exception {
    for (int kind = 0; kind < 3; kind++) {
      String name = "patch/conflict/Fixture" + kind;
      String[] interfaces =
          kind == 2
              ? new String[] {"java/lang/Runnable", "java/lang/$Datadog$KeyWithValue"}
              : new String[] {"java/lang/Runnable"};
      ClassWriter writer = new ClassWriter(0);
      final int conflict = kind;
      new ClassReader(type(name, ACC_PUBLIC, "java/lang/Object", interfaces))
          .accept(
              new ClassVisitor(ASM9, writer) {
                @Override
                public void visitEnd() {
                  if (conflict == 0) {
                    super.visitField(
                            ACC_PUBLIC, "__datadogStore$0", "Ljava/lang/Object;", null, null)
                        .visitEnd();
                  }
                  if (conflict == 1) {
                    MethodVisitor method =
                        super.visitMethod(ACC_PUBLIC, "$get$__dd_instrument$", "()V", null, null);
                    method.visitCode();
                    method.visitInsn(RETURN);
                    method.visitMaxs(0, 1);
                    method.visitEnd();
                  }
                  super.visitEnd();
                }
              },
              0);
      byte[] bytes = writer.toByteArray();
      Class<?> type =
          HierarchyFixtures.loader(Collections.emptyMap()).define(bytes, 0, bytes.length);
      assertThat(type.getDeclaredFields()).hasSize(kind == 0 ? 1 : 0);
      assertThat(type.getDeclaredMethods()).hasSize(kind == 1 ? 1 : 0);
      assertThat(type.getInterfaces())
          .extracting(c -> c.getName().replace('.', '/'))
          .containsExactly(interfaces);
      if (kind < 2) {
        Runnable key = (Runnable) type.getDeclaredConstructor().newInstance();
        ObjectStore<Runnable, String> store = ObjectStore.of(Runnable.class, String.class);
        store.put(key, "weak");
        assertThat(store.get(key)).isEqualTo("weak");
        assertThat(
                GlobalObjectStore.get(
                    key,
                    ObjectStoreIds.objectStoreId(Runnable.class.getName(), String.class.getName())))
            .isEqualTo("weak");
      }
    }
  }

  private static HierarchyFixtures.Loader family(String prefix) {
    return HierarchyFixtures.loader(classes(prefix));
  }

  private static Map<String, byte[]> classes(String prefix) {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        prefix + "/Root",
        type(prefix + "/Root", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    classes.put(
        prefix + "/Both",
        type(prefix + "/Both", ACC_PUBLIC, prefix + "/Root", "java/lang/AutoCloseable"));
    return classes;
  }

  private static Object field(Class<?> type, Object key, int ordinal) throws Exception {
    Field field = type.getDeclaredField("__datadogStore$" + ordinal);
    field.setAccessible(true);
    return field.get(key);
  }

  static List<String> layout(Class<?> type) {
    List<String> result = new ArrayList<>();
    for (Field field : type.getDeclaredFields()) {
      result.add("field:" + field.getName() + ":" + field.getModifiers());
    }
    for (Method method : type.getDeclaredMethods()) {
      result.add("method:" + method.toString() + ":" + method.getModifiers());
    }
    for (Class<?> iface : type.getInterfaces()) {
      result.add("interface:" + iface.getName());
    }
    Collections.sort(result);
    return result;
  }
}
