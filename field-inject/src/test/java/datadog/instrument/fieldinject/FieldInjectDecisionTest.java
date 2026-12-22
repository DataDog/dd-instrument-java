package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.FieldInjectDecider.isEmpty;
import static datadog.instrument.fieldinject.HierarchyFixtures.clazz;
import static datadog.instrument.fieldinject.HierarchyFixtures.iface;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;

import datadog.instrument.classinject.ClassPreloader;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.fieldinject.HierarchyFixtures.Family;
import datadog.instrument.fieldinject.HierarchyFixtures.FixtureLoader;
import datadog.instrument.fieldinject.StubMarkerTransformer.Decided;
import datadog.instrument.fieldinject.StubMarkerTransformer.Route;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.instrument.Instrumentation;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Decisions for classes defined through the preloading hook; runs in its own JVM. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED")
class FieldInjectDecisionTest {

  static final String KEY_CLASS = "datadog/instrument/fieldinject/KeyWithValue";

  static Instrumentation inst;
  static InjectableStores stores;
  static FieldInjectDecider decider;
  static StubMarkerTransformer stub;
  static Family family;
  static FixtureLoader preLoader;
  static Class<?> keyWithValue;
  static Class<?> detached;

  /** Shared key types: K and J interfaces, B a class, U is never indexed. */
  static Map<String, byte[]> base() {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    bytecode.put("fixture/K", iface("fixture/K"));
    bytecode.put("fixture/J", iface("fixture/J"));
    bytecode.put("fixture/U", iface("fixture/U"));
    bytecode.put("fixture/B", clazz("fixture/B", "java/lang/Object"));
    return bytecode;
  }

  @BeforeAll
  static void setUp() throws Exception {
    inst = TestAgent.getInstrumentation();

    // (1) a superclass loaded before enable
    Map<String, byte[]> pre = base();
    pre.put("fixture/pre/P", clazz("fixture/pre/P", "java/lang/Object", "fixture/K"));
    preLoader = new FixtureLoader(pre);
    Class<?> preExisting = preLoader.loadClass("fixture.pre.P");

    // (2) one snapshot over the fixture key types, and one decider
    family = HierarchyFixtures.family("fixture/family", 80, 7);
    Map<String, Set<String>> storeMap = new LinkedHashMap<>();
    storeMap.put("fixture.K", values("fixture.V1"));
    storeMap.put("fixture.J", values("fixture.V2"));
    storeMap.put("fixture.B", values("fixture.V3"));
    for (String keyType : family.interfaces.subList(0, 3)) {
      storeMap.put(keyType.replace('/', '.'), values("fixture.V1", "fixture.V2"));
    }
    for (String keyType : family.classes.subList(0, 3)) {
      storeMap.put(keyType.replace('/', '.'), values("fixture.V1"));
    }
    stores = InjectableStores.snapshot(storeMap);
    decider =
        new FieldInjectDecider(
            stores, name -> name.startsWith("fixture/ignored/"), false, KEY_CLASS);

    // warm the decider so its own classes are loaded before it runs inside the hook
    keyWithValue = Class.forName(decider.keyClassName);
    detached = Class.forName(decider.detachedClassName);
    assertNotNull(decider.decision(preLoader, ACC_PUBLIC, "warm/W", preExisting, new Class<?>[0]));
    assertNotNull(
        decider.decideIncomplete(preLoader, ClassFile.header(clazz("warm/W", "fixture/pre/P"))));

    // (3) the stub transformer, then (4) preloading with the decider as listener
    stub = new StubMarkerTransformer(decider, "fixture/");
    inst.addTransformer(stub, false);
    ClassPreloader.enableClassPreloading(inst, decider);
  }

  @AfterAll
  static void tearDown() {
    inst.removeTransformer(stub);
  }

  @AfterEach
  void noTransformFailures() {
    assertTrue(stub.failures.isEmpty(), () -> "transform failures: " + stub.failures);
  }

  private static Set<String> values(String... names) {
    return new LinkedHashSet<>(Arrays.asList(names));
  }

  private static BitSet bits(long[] bits) {
    return BitSet.valueOf(bits);
  }

  private static BitSet storesOf(String... keyTypes) {
    long[] keys = new long[(stores.applicabilityBitCount() + 63) >>> 6];
    for (String keyType : keyTypes) {
      int ordinal = stores.keyTypes().apply(keyType);
      keys[ordinal >>> 6] |= 1L << ordinal;
    }
    return bits(stores.storesForKeys(keys));
  }

  /** Reconstructs declared stores from coverage and the class's own marker. */
  static BitSet declared(Class<?> type) {
    for (Class<?> iface : type.getInterfaces()) {
      if (iface.getName().equals(decider.keyClassName)) {
        BitSet declared = bits(decider.coverage(type));
        Class<?> superClass = type.getSuperclass();
        if (superClass != null) {
          declared.andNot(bits(decider.coverage(superClass)));
        }
        return declared;
      }
      if (iface.getName().equals(decider.detachedClassName)) {
        return bits(decider.coverage(type));
      }
    }
    return new BitSet();
  }

  private static Decided decided(String internalName) {
    Decided decided = stub.last(internalName);
    assertNotNull(decided, internalName + " was never transformed");
    return decided;
  }

  private static FixtureLoader loader() {
    return new FixtureLoader(base());
  }

  @Test
  void topMostAssignableClassDeclares() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/top/A", clazz("fixture/top/A", "java/lang/Object", "fixture/K"));
    loader.bytecode.put("fixture/top/C", clazz("fixture/top/C", "fixture/top/A"));
    loader.bytecode.put("fixture/top/D", clazz("fixture/top/D", "fixture/top/C"));

    Class<?> d = loader.loadClass("fixture.top.D");
    Class<?> c = d.getSuperclass();
    Class<?> a = c.getSuperclass();

    assertEquals(storesOf("fixture.K"), declared(a));
    assertTrue(Arrays.asList(a.getInterfaces()).contains(keyWithValue));
    assertEquals(Route.COMPLETE, decided("fixture/top/A").route);
    assertEquals(storesOf("fixture.K"), bits(decided("fixture/top/A").decision.declared));

    assertTrue(declared(c).isEmpty());
    assertTrue(declared(d).isEmpty());
    assertNull(decided("fixture/top/C").decision);
    assertNull(decided("fixture/top/D").decision);
  }

  @Test
  void subclassDoesNotRedeclare() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/sub/B2", clazz("fixture/sub/B2", "fixture/B"));
    loader.bytecode.put("fixture/sub/B3", clazz("fixture/sub/B3", "fixture/sub/B2", "fixture/J"));

    Class<?> b3 = loader.loadClass("fixture.sub.B3");
    Class<?> b2 = b3.getSuperclass();
    Class<?> b = b2.getSuperclass();

    assertEquals(storesOf("fixture.B"), declared(b));
    assertTrue(declared(b2).isEmpty());
    assertEquals(storesOf("fixture.J"), declared(b3));
  }

  @Test
  void interfacesNeverDeclare() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/ifc/K2", iface("fixture/ifc/K2", "fixture/K"));
    loader.bytecode.put(
        "fixture/ifc/X", clazz("fixture/ifc/X", "java/lang/Object", "fixture/ifc/K2"));

    Class<?> x = loader.loadClass("fixture.ifc.X");
    Class<?> k2 = x.getInterfaces()[0];

    assertNull(decided("fixture/ifc/K2").decision);
    assertEquals(1, k2.getInterfaces().length, "no marker on interfaces");
    assertTrue(isEmpty(decider.coverage(k2)));
    assertEquals(storesOf("fixture.K"), declared(x));
  }

  @Test
  void ignoredNamesNeverDeclare() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/ignored/X", clazz("fixture/ignored/X", "java/lang/Object", "fixture/K"));
    loader.bytecode.put("fixture/ign/Y", clazz("fixture/ign/Y", "fixture/ignored/X"));

    Class<?> y = loader.loadClass("fixture.ign.Y");
    Class<?> x = y.getSuperclass();

    assertNull(decided("fixture/ignored/X").decision);
    assertFalse(keyWithValue.isAssignableFrom(x));
    assertTrue(declared(x).isEmpty());
    assertEquals(storesOf("fixture.K"), declared(y));
  }

  @Test
  void preExistingSuperclassPushesFieldDown() throws Exception {
    FixtureLoader loader =
        new FixtureLoader(
            preLoader,
            Collections.singletonMap("fixture/pre/Q", clazz("fixture/pre/Q", "fixture/pre/P")));

    Class<?> q = loader.loadClass("fixture.pre.Q");
    Class<?> p = q.getSuperclass();

    assertFalse(keyWithValue.isAssignableFrom(p), "P was defined before enable");
    assertTrue(isEmpty(decider.coverage(p)));
    assertEquals(storesOf("fixture.K"), declared(q));
    assertFalse(decided("fixture/pre/Q").decision.delegateToSuper);
  }

  @Test
  void replayEqualsTransformTimeDecision() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.putAll(family.bytecode);

    int declaring = 0;
    for (String name : family.shuffledNames(11)) {
      loader.loadClass(name);
    }
    for (String internalName : family.bytecode.keySet()) {
      Class<?> type = loader.loadClass(internalName.replace('/', '.'));
      Decided decided = decided(internalName);
      assertEquals(Route.COMPLETE, decided.route, internalName);
      BitSet expected = decided.decision == null ? new BitSet() : bits(decided.decision.declared);
      if (!expected.isEmpty()) {
        declaring++;
      }
      assertEquals(expected, declared(type), internalName);

      BitSet coverage =
          type.getSuperclass() != null
              ? bits(decider.coverage(type.getSuperclass()))
              : new BitSet();
      coverage.or(expected);
      assertEquals(coverage, bits(decider.coverage(type)), internalName);
    }
    assertTrue(declaring > 3, "family should exercise several declaring classes: " + declaring);
  }

  @Test
  void decisionCarriesDelegateToSuper() throws Throwable {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/dlg/A", clazz("fixture/dlg/A", "java/lang/Object", "fixture/K"));
    loader.bytecode.put("fixture/dlg/C", clazz("fixture/dlg/C", "fixture/dlg/A", "fixture/J"));
    byte[] detachedBytes = clazz("fixture/dlg/E", "fixture/dlg/A", "fixture/J");

    Class<?> c = loader.loadClass("fixture.dlg.C");
    assertFalse(decided("fixture/dlg/A").decision.delegateToSuper);
    assertFalse(isEmpty(decider.coverage(c.getSuperclass())));
    assertTrue(decided("fixture/dlg/C").decision.delegateToSuper);

    Class<?> e = DefineWithoutContext.define(loader, detachedBytes);
    InjectDecision decision = decided("fixture/dlg/E").decision;
    assertTrue(decision.detached);
    assertFalse(decision.delegateToSuper, "detached decisions never delegate");
    assertTrue(Arrays.asList(e.getInterfaces()).contains(detached));
  }

  @Test
  void noApplicabilityMeansEmptyCoverage() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/none/N", clazz("fixture/none/N", "java/lang/Object"));
    loader.bytecode.put("fixture/none/N2", clazz("fixture/none/N2", "fixture/none/N"));
    loader.bytecode.put("fixture/none/A", clazz("fixture/none/A", "java/lang/Object", "fixture/K"));
    loader.bytecode.put("fixture/none/A2", clazz("fixture/none/A2", "fixture/none/A"));

    Class<?> n2 = loader.loadClass("fixture.none.N2");
    Class<?> a2 = loader.loadClass("fixture.none.A2");

    assertSame(InjectionState.EMPTY, decider.of(n2.getSuperclass()));
    assertSame(InjectionState.EMPTY, decider.of(n2));
    assertSame(decider.of(a2.getSuperclass()), decider.of(a2));
  }

  @Test
  void unindexedStoreIsNeverDeclared() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put(
        "fixture/unx/X", clazz("fixture/unx/X", "java/lang/Object", "fixture/K", "fixture/U"));
    loader.bytecode.put("fixture/unx/Y", clazz("fixture/unx/Y", "java/lang/Object", "fixture/U"));

    Class<?> x = loader.loadClass("fixture.unx.X");
    Class<?> y = loader.loadClass("fixture.unx.Y");

    assertEquals(storesOf("fixture.K"), bits(decided("fixture/unx/X").decision.declared));
    assertEquals(storesOf("fixture.K"), declared(x));
    assertNull(decided("fixture/unx/Y").decision);
    assertFalse(keyWithValue.isAssignableFrom(y));
  }

  @Test
  void inheritedMarkerOnlySubclass() throws Exception {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/inh/A", clazz("fixture/inh/A", "java/lang/Object", "fixture/K"));
    loader.bytecode.put("fixture/inh/Sub", clazz("fixture/inh/Sub", "fixture/inh/A"));
    loader.bytecode.put("fixture/inh/Trigger", clazz("fixture/inh/Trigger", "java/lang/Object"));

    Class<?> a = loader.loadClass("fixture.inh.A");
    stub.duringTransform.put(
        "fixture/inh/Trigger",
        () -> {
          try {
            loader.loadClass("fixture.inh.Sub");
          } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
          }
        });
    loader.loadClass("fixture.inh.Trigger");
    Class<?> sub = loader.loadClass("fixture.inh.Sub");

    assertNull(stub.last("fixture/inh/Sub"), "defined inside our own transformer");
    assertEquals(0, sub.getInterfaces().length);
    assertTrue(keyWithValue.isAssignableFrom(sub));
    assertTrue(declared(sub).isEmpty());
    assertArrayEquals(decider.coverage(a), decider.coverage(sub));
  }

  @Test
  void duplicateDefineLeavesStateUnchanged() throws Throwable {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/dup/A", clazz("fixture/dup/A", "java/lang/Object", "fixture/K"));
    byte[] detachedBytes = clazz("fixture/dup/X", "java/lang/Object", "fixture/K");

    Class<?> a = loader.loadClass("fixture.dup.A");
    BitSet before = bits(decider.coverage(a));
    assertThrows(LinkageError.class, () -> loader.defineAgain("fixture/dup/A"));
    assertEquals(2, stub.decided.get("fixture/dup/A").size(), "duplicate reached the transformer");
    assertEquals(before, bits(decider.coverage(a)));

    Class<?> x = DefineWithoutContext.define(loader, detachedBytes);
    BitSet detachedBefore = bits(decider.coverage(x));
    assertThrows(LinkageError.class, () -> DefineWithoutContext.define(loader, detachedBytes));
    assertEquals(detachedBefore, bits(decider.coverage(x)));
    assertEquals(storesOf("fixture.K"), detachedBefore);
  }

  @Test
  void incompletePathNeverPredictsCoverage() throws Throwable {
    FixtureLoader loader = loader();
    loader.bytecode.put("fixture/inc/P", clazz("fixture/inc/P", "java/lang/Object", "fixture/K"));
    byte[] childBytes = clazz("fixture/inc/Ch", "fixture/inc/P");

    Class<?> child = DefineWithoutContext.define(loader, childBytes);

    Decided decided = decided("fixture/inc/Ch");
    assertEquals(Route.NO_CONTEXT, decided.route);
    assertTrue(decided.decision.detached);
    assertFalse(decided.decision.serializable);
    assertEquals(storesOf("fixture.K"), bits(decided.decision.declared));
    assertTrue(Arrays.asList(child.getInterfaces()).contains(detached));
    assertEquals(storesOf("fixture.K"), declared(child));
  }

  @Test
  void failedPreloadTakesIncompletePath() {
    FixtureLoader loader = loader().resourceOnly("fixture/fail/P");
    loader.bytecode.put("fixture/fail/P", clazz("fixture/fail/P", "java/lang/Object", "fixture/K"));
    loader.bytecode.put("fixture/fail/Ch", clazz("fixture/fail/Ch", "fixture/fail/P"));

    assertThrows(NoClassDefFoundError.class, () -> loader.loadClass("fixture.fail.Ch"));

    Decided decided = decided("fixture/fail/Ch");
    assertEquals(Route.INCOMPLETE, decided.route);
    assertTrue(decided.decision.detached);
    assertEquals(storesOf("fixture.K"), bits(decided.decision.declared));
    assertTrue(loader.reads("fixture/fail/P") > 0);
  }

  @Test
  void incompleteResourceCycleTerminates() {
    FixtureLoader loader = loader().resourceOnly("fixture/cyc/A", "fixture/cyc/B");
    loader.bytecode.put("fixture/cyc/A", clazz("fixture/cyc/A", "fixture/cyc/B"));
    loader.bytecode.put("fixture/cyc/B", clazz("fixture/cyc/B", "fixture/cyc/A"));
    byte[] childBytes = clazz("fixture/cyc/Ch", "fixture/cyc/A", "fixture/K");

    assertThrows(Throwable.class, () -> DefineWithoutContext.define(loader, childBytes));

    Decided decided = decided("fixture/cyc/Ch");
    assertEquals(Route.NO_CONTEXT, decided.route);
    assertEquals(storesOf("fixture.K"), bits(decided.decision.declared));
    assertTrue(decided.decision.serializable, "a cycle makes serializability unknown");
    assertEquals(1, loader.reads("fixture/cyc/A"));
    assertEquals(1, loader.reads("fixture/cyc/B"));
  }
}
