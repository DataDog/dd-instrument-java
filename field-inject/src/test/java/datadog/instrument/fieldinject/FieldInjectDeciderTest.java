package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.FieldInjectDecider.has;
import static datadog.instrument.fieldinject.FieldInjectDecider.isEmpty;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.Serializable;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class FieldInjectDeciderTest {

  static final String KEY_CLASS = "datadog/instrument/fieldinject/KeyWithValue";

  static final List<String> KEY_TYPES =
      Arrays.asList(
          "java.lang.Runnable",
          "java.util.AbstractMap",
          "java.io.Serializable",
          "java.lang.AutoCloseable");

  static final List<Class<?>> JDK_CLASSES =
      Arrays.asList(
          Object.class,
          String.class,
          Integer.class,
          AtomicInteger.class,
          Thread.class,
          Runnable.class,
          ArrayList.class,
          HashMap.class,
          LinkedHashMap.class,
          TreeMap.class,
          ConcurrentHashMap.class,
          Properties.class,
          AbstractMap.class,
          Map.class,
          Closeable.class,
          AutoCloseable.class,
          FileInputStream.class,
          ScheduledExecutorService.class,
          ScheduledThreadPoolExecutor.class,
          Serializable.class,
          int[].class,
          Object[].class,
          Collections.emptyMap().getClass());

  @SuppressWarnings("serial")
  static class SubMap extends HashMap<Object, Object> {}

  @SuppressWarnings("serial")
  static class RunnableMap extends HashMap<Object, Object> implements Runnable {
    @Override
    public void run() {}
  }

  static class Plain {}

  static InjectableStores stores() {
    Map<String, Set<String>> stores = new java.util.LinkedHashMap<>();
    for (String keyType : KEY_TYPES) {
      stores.put(keyType, new LinkedHashSet<>(Collections.singletonList("test.Value")));
    }
    return InjectableStores.snapshot(stores);
  }

  static FieldInjectDecider decider(InjectableStores stores) {
    return new FieldInjectDecider(stores, name -> false, false, KEY_CLASS);
  }

  static String internalName(Class<?> c) {
    return c.getName().replace('.', '/');
  }

  @Test
  void matchesIsAssignableFromByName() throws ClassNotFoundException {
    InjectableStores stores = stores();
    FieldInjectDecider decider = decider(stores);
    for (String keyType : KEY_TYPES) {
      int ordinal = stores.keyTypes().apply(keyType);
      Class<?> key = Class.forName(keyType);
      for (Class<?> c : JDK_CLASSES) {
        assertEquals(
            key.isAssignableFrom(c),
            has(decider.of(c).applicable, ordinal),
            c.getName() + " vs " + keyType);
      }
    }
  }

  @Test
  void sharesInstancesWithSuperclass() {
    FieldInjectDecider decider = decider(stores());

    assertSame(InjectionState.EMPTY, decider.of(Object.class));
    assertSame(InjectionState.EMPTY, decider.of(Plain.class));
    assertSame(decider.of(HashMap.class), decider.of(SubMap.class));
    assertSame(decider.of(HashMap.class), decider.of(LinkedHashMap.class));

    InjectionState runnableMap = decider.of(RunnableMap.class);
    assertNotSame(decider.of(HashMap.class), runnableMap);
    assertSame(decider.of(HashMap.class).coverage, runnableMap.coverage);
    assertTrue(isEmpty(runnableMap.coverage));

    assertSame(decider.of(HashMap.class), decider.of(HashMap.class), "memoised");
  }

  @Test
  void headerFormMatchesDefinedForm() {
    FieldInjectDecider decider = decider(stores());
    for (Class<?> c : JDK_CLASSES) {
      assertArrayEquals(
          decider.of(c).applicable,
          decider.applicable(internalName(c), c.getSuperclass(), c.getInterfaces()),
          c.getName());
    }
    assertArrayEquals(
        decider.of(RunnableMap.class).applicable,
        decider.applicable(
            internalName(RunnableMap.class), HashMap.class, new Class<?>[] {Runnable.class}));

    // nothing added: the parent's array is returned as-is
    assertSame(
        decider.of(HashMap.class).applicable,
        decider.applicable("test/NewMap", HashMap.class, new Class<?>[0]));
    assertSame(
        InjectionState.EMPTY.applicable, decider.applicable("test/Nothing", null, new Class<?>[0]));
  }

  static ClassHeader header(int access, String name, String superName, String... interfaces) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(Opcodes.V1_8, access, name, null, superName, interfaces);
    cw.visitEnd();
    return ClassFile.header(cw.toByteArray());
  }

  static long[] storesFor(InjectableStores stores, String... keyTypes) {
    long[] keys = new long[1];
    for (String keyType : keyTypes) {
      int ordinal = stores.keyTypes().apply(keyType);
      keys[ordinal >>> 6] |= 1L << ordinal;
    }
    return stores.storesForKeys(keys);
  }

  @Test
  void bootLoaderEligibilityFollowsFlag() {
    InjectableStores stores = stores();
    FieldInjectDecider ineligible = new FieldInjectDecider(stores, name -> false, false, KEY_CLASS);
    FieldInjectDecider eligible = new FieldInjectDecider(stores, name -> false, true, KEY_CLASS);
    ClassLoader app = FieldInjectDeciderTest.class.getClassLoader();
    Class<?>[] runnable = {Runnable.class};

    assertTrue(
        isEmpty(ineligible.decide(null, Opcodes.ACC_PUBLIC, "test/Boot", Object.class, runnable)));
    assertFalse(
        isEmpty(eligible.decide(null, Opcodes.ACC_PUBLIC, "test/Boot", Object.class, runnable)));
    assertFalse(
        isEmpty(ineligible.decide(app, Opcodes.ACC_PUBLIC, "test/App", Object.class, runnable)));

    ClassHeader header =
        header(Opcodes.ACC_PUBLIC, "test/Boot", "java/lang/Object", "java/lang/Runnable");
    assertNull(ineligible.decideIncomplete(null, header));
    assertNotNull(eligible.decideIncomplete(null, header));
    assertNotNull(ineligible.decideIncomplete(app, header));
  }

  @Test
  void interfacesAndIgnoredNamesNeverDecide() {
    InjectableStores stores = stores();
    FieldInjectDecider decider =
        new FieldInjectDecider(stores, name -> name.startsWith("test/ignored/"), true, KEY_CLASS);
    ClassLoader app = FieldInjectDeciderTest.class.getClassLoader();
    Class<?>[] runnable = {Runnable.class};
    int iface = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;

    assertTrue(isEmpty(decider.decide(app, iface, "test/Iface", null, runnable)));
    assertNull(decider.decision(app, iface, "test/Iface", null, runnable));
    assertNull(
        decider.decideIncomplete(
            app, header(iface, "test/Iface", "java/lang/Object", "java/lang/Runnable")));

    assertTrue(
        isEmpty(decider.decide(app, Opcodes.ACC_PUBLIC, "test/ignored/X", Object.class, runnable)));
    assertNull(
        decider.decideIncomplete(
            app,
            header(
                Opcodes.ACC_PUBLIC, "test/ignored/X", "java/lang/Object", "java/lang/Runnable")));
  }

  @Test
  void definedDecisionSubtractsSuperclassCoverage() {
    InjectableStores stores = stores();
    FieldInjectDecider decider = decider(stores);
    ClassLoader app = FieldInjectDeciderTest.class.getClassLoader();

    InjectDecision decision =
        decider.decision(app, Opcodes.ACC_PUBLIC, "test/Task", Thread.class, new Class<?>[0]);
    assertNotNull(decision);
    assertArrayEquals(storesFor(stores, "java.lang.Runnable"), decision.declared);
    assertFalse(decision.detached);
    assertFalse(decision.delegateToSuper, "Thread was never injected");
    assertFalse(decision.serializable);

    assertNull(
        decider.decision(app, Opcodes.ACC_PUBLIC, "test/Plain", Object.class, new Class<?>[0]));
  }

  @Test
  void incompleteDecisionReadsParentClassFiles() {
    InjectableStores stores = stores();
    FieldInjectDecider decider = decider(stores);
    ClassLoader app = FieldInjectDeciderTest.class.getClassLoader();

    InjectDecision map =
        decider.decideIncomplete(
            app, header(Opcodes.ACC_PUBLIC, "test/Map", "java/util/HashMap", "java/lang/Runnable"));
    assertNotNull(map);
    assertArrayEquals(
        storesFor(stores, "java.util.AbstractMap", "java.io.Serializable", "java.lang.Runnable"),
        map.declared);
    assertTrue(map.detached);
    assertFalse(map.delegateToSuper);
    assertTrue(map.serializable);

    InjectDecision thread =
        decider.decideIncomplete(app, header(Opcodes.ACC_PUBLIC, "test/Task", "java/lang/Thread"));
    assertNotNull(thread);
    assertArrayEquals(storesFor(stores, "java.lang.Runnable"), thread.declared);
    assertFalse(thread.serializable);

    // an unreadable parent adds no key types, but makes serializability unknown
    InjectDecision unknown =
        decider.decideIncomplete(
            app, header(Opcodes.ACC_PUBLIC, "test/Orphan", "test/Missing", "java/lang/Runnable"));
    assertNotNull(unknown);
    assertArrayEquals(storesFor(stores, "java.lang.Runnable"), unknown.declared);
    assertTrue(unknown.serializable);
  }
}
