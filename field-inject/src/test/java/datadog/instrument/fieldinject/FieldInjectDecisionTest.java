package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.HierarchyFixtures.type;
import static org.assertj.core.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classinject.ClassPreloader;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.testing.TestAgent;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class FieldInjectDecisionTest {
  private static FieldInjectDecider decider;
  private static StubMarkerTransformer transformer;
  private static HierarchyFixtures.Loader preExisting;

  @BeforeAll
  static void enable() throws Exception {
    Map<String, byte[]> existing = new HashMap<>();
    existing.put(
        "decision/existing/Parent",
        type("decision/existing/Parent", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    existing.put(
        "decision/existing/Child",
        type("decision/existing/Child", ACC_PUBLIC, "decision/existing/Parent"));
    preExisting = HierarchyFixtures.loader(existing);
    preExisting.loadClass("decision.existing.Parent");
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("java.lang.Runnable", Collections.singleton("java.lang.String"));
    stores.put("java.lang.AutoCloseable", Collections.singleton("java.lang.Object"));
    decider =
        new FieldInjectDecider(
            InjectableStores.snapshot(stores),
            name -> name.contains("/Ignored"),
            false,
            "datadog/instrument/fieldinject/KeyWithValue");
    ClassDefinitionContext.take(null, "warmup");
    decider.decision(
        FieldInjectDecisionTest.class.getClassLoader(),
        ACC_PUBLIC,
        "warmup/Class",
        Object.class,
        new Class<?>[] {Runnable.class});
    decider.decideIncomplete(
        FieldInjectDecisionTest.class.getClassLoader(),
        ClassFile.header(
            type("warmup/Class", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable")));
    StubMarkerTransformer.mark(
        type("warmup/Class", ACC_PUBLIC, "java/lang/Object"), decider.keyClass);
    transformer = new StubMarkerTransformer(decider);
    TestAgent.getInstrumentation().addTransformer(transformer, false);
    ClassPreloader.enableClassPreloading(TestAgent.getInstrumentation(), decider);
  }

  @Test
  void topMostAssignableClassDeclaresAndSubclassDoesNotRedeclare() throws Exception {
    HierarchyFixtures.Loader loader = family("decision/top");
    Class<?> child = loader.loadClass("decision.top.Child");
    Class<?> root = child.getSuperclass();
    assertThat(transformer.decision(root).declared).containsExactly(1);
    assertThat(transformer.decision(child)).isNull();
    assertThat(decider.coverage(child)).containsExactly(1);
    assertThat(declared(child)).isEmpty();
    assertThat(decider.of(child)).isSameAs(decider.of(root));
  }

  @Test
  void interfacesNeverDeclareAndIgnoredNamesNeverDeclare() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        "decision/eligibility/I",
        type(
            "decision/eligibility/I",
            ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE,
            "java/lang/Object",
            "java/lang/Runnable"));
    classes.put(
        "decision/eligibility/Ignored",
        type("decision/eligibility/Ignored", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    classes.put(
        "decision/eligibility/Child",
        type("decision/eligibility/Child", ACC_PUBLIC, "decision/eligibility/Ignored"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    assertThat(declared(loader.loadClass("decision.eligibility.I"))).isEmpty();
    assertThat(declared(loader.loadClass("decision.eligibility.Ignored"))).isEmpty();
    Class<?> child = loader.loadClass("decision.eligibility.Child");
    assertThat(transformer.decision(child).declared).containsExactly(1);
  }

  @Test
  void preExistingSuperclassPushesFieldDown() throws Exception {
    Class<?> child = preExisting.loadClass("decision.existing.Child");
    assertThat(decider.coverage(child.getSuperclass())).isEmpty();
    assertThat(transformer.decision(child).declared).containsExactly(1);
    assertThat(transformer.decision(child).delegateToSuper).isFalse();
  }

  @Test
  void replayEqualsTransformTimeDecision() throws Exception {
    Map<String, byte[]> classes = new LinkedHashMap<>();
    classes.put(
        "decision/replay/Root",
        type("decision/replay/Root", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    classes.put(
        "decision/replay/Ignored",
        type(
            "decision/replay/Ignored",
            ACC_PUBLIC,
            "decision/replay/Root",
            "java/lang/AutoCloseable"));
    classes.put(
        "decision/replay/Both",
        type("decision/replay/Both", ACC_PUBLIC, "decision/replay/Ignored"));
    classes.put(
        "decision/replay/Leaf", type("decision/replay/Leaf", ACC_PUBLIC, "decision/replay/Both"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    loader.loadClass("decision.replay.Leaf");
    for (String name : classes.keySet()) {
      Class<?> c = loader.loadClass(name.replace('/', '.'));
      InjectDecision decision = transformer.decision(c);
      assertThat(declared(c)).containsExactly(decision == null ? new long[0] : decision.declared);
      long expected =
          word(decider.coverage(c.getSuperclass()))
              | (decision == null ? 0 : word(decision.declared));
      assertThat(word(decider.coverage(c))).isEqualTo(expected);
    }
  }

  @Test
  void decisionCarriesDelegateToSuper() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        "decision/delegate/Root",
        type("decision/delegate/Root", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    classes.put(
        "decision/delegate/Both",
        type(
            "decision/delegate/Both",
            ACC_PUBLIC,
            "decision/delegate/Root",
            "java/lang/AutoCloseable"));
    Class<?> both = HierarchyFixtures.loader(classes).loadClass("decision.delegate.Both");
    assertThat(transformer.decision(both).declared).containsExactly(2);
    assertThat(transformer.decision(both).delegateToSuper).isTrue();
    assertThat(transformer.decision(both).detached).isFalse();
  }

  @Test
  void noApplicabilityMeansEmptyCoverageAndUnindexedStoreIsNeverDeclared() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        "decision/unindexed/Only",
        type(
            "decision/unindexed/Only",
            ACC_PUBLIC,
            "java/lang/Object",
            "java/util/concurrent/Callable"));
    classes.put(
        "decision/unindexed/Both",
        type(
            "decision/unindexed/Both",
            ACC_PUBLIC,
            "java/lang/Object",
            "java/util/concurrent/Callable",
            "java/lang/Runnable"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    assertThat(decider.of(loader.loadClass("decision.unindexed.Only")))
        .isSameAs(InjectionState.EMPTY);
    assertThat(transformer.decision(loader.loadClass("decision.unindexed.Both")).declared)
        .containsExactly(1);
  }

  @Test
  void inheritedMarkerOnlySubclass() throws Exception {
    HierarchyFixtures.Loader loader = family("decision/inherited");
    Class<?> root = loader.loadClass("decision.inherited.Root");
    AtomicReference<Class<?>> nested = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    ClassFileTransformer callback =
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader l, String name, Class<?> c, ProtectionDomain d, byte[] b) {
            if (l == loader && "decision/inherited/Trigger".equals(name)) {
              try {
                nested.set(loader.loadClass("decision.inherited.Child"));
              } catch (Throwable t) {
                failure.set(t);
              }
            }
            return null;
          }
        };
    TestAgent.getInstrumentation().addTransformer(callback);
    try {
      byte[] trigger = type("decision/inherited/Trigger", ACC_PUBLIC, "java/lang/Object");
      loader.define(trigger, 0, trigger.length);
      assertThat(failure.get()).isNull();
      assertThat(nested.get()).isNotNull();
      assertThat(nested.get().getInterfaces()).isEmpty();
      assertThat(declared(nested.get())).isEmpty();
      assertThat(decider.coverage(nested.get())).isSameAs(decider.coverage(root));
    } finally {
      TestAgent.getInstrumentation().removeTransformer(callback);
    }
  }

  @Test
  void duplicateDefineLeavesStateUnchanged() throws Exception {
    HierarchyFixtures.Loader loader = family("decision/duplicate");
    Class<?> root = loader.loadClass("decision.duplicate.Root");
    InjectionState before = decider.of(root);
    byte[] bytes =
        type("decision/duplicate/Root", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable");
    assertThatThrownBy(() -> loader.define(bytes, 0, bytes.length))
        .isInstanceOf(LinkageError.class);
    assertThat(decider.of(root)).isSameAs(before);
    assertThat(before.coverage).containsExactly(1);
  }

  @Test
  void incompletePathNeverPredictsCoverage() throws Exception {
    HierarchyFixtures.Loader loader = family("decision/incomplete");
    byte[] child = type("decision/incomplete/Child", ACC_PUBLIC, "decision/incomplete/Root");
    Class<?> defined = DefineWithoutContext.define(loader, child);
    assertThat(transformer.decision(defined).detached).isTrue();
    assertThat(transformer.decision(defined).delegateToSuper).isFalse();
    assertThat(transformer.decision(defined).declared).containsExactly(1);
    assertThat(defined.getInterfaces())
        .extracting(Class::getName)
        .containsExactly(decider.detachedKeyName);
    assertThat(declared(defined)).containsExactly(1);
  }

  @Test
  void failedPreloadTakesIncompletePath() throws Exception {
    HierarchyFixtures.Loader loader = family("decision/failed");
    loader.failNext("decision.failed.Root");
    Class<?> child = loader.loadClass("decision.failed.Child");
    assertThat(transformer.decision(child).detached).isTrue();
    assertThat(transformer.decision(child).declared).containsExactly(1);
    assertThat(child.getInterfaces())
        .extracting(Class::getName)
        .containsExactly(decider.detachedKeyName);
  }

  @Test
  void incompleteResourceCycleTerminates() {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put("decision/cycle/A", type("decision/cycle/A", ACC_PUBLIC, "decision/cycle/B"));
    classes.put("decision/cycle/B", type("decision/cycle/B", ACC_PUBLIC, "decision/cycle/A"));
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(classes);
    byte[] child =
        type("decision/cycle/Child", ACC_PUBLIC, "decision/cycle/A", "java/lang/Runnable");
    assertThatThrownBy(() -> DefineWithoutContext.define(loader, child))
        .isInstanceOf(LinkageError.class);
    InjectDecision result = transformer.decision(loader, "decision/cycle/Child");
    assertThat(result).isNotNull();
    assertThat(result.declared).containsExactly(1);
    assertThat(result.serializable).isTrue();
    assertThat(loader.resourceReads.get("decision/cycle/A.class")).isEqualTo(1);
    assertThat(loader.resourceReads.get("decision/cycle/B.class")).isEqualTo(1);
  }

  private static HierarchyFixtures.Loader family(String prefix) {
    Map<String, byte[]> classes = new HashMap<>();
    classes.put(
        prefix + "/Root",
        type(prefix + "/Root", ACC_PUBLIC, "java/lang/Object", "java/lang/Runnable"));
    classes.put(prefix + "/Child", type(prefix + "/Child", ACC_PUBLIC, prefix + "/Root"));
    return HierarchyFixtures.loader(classes);
  }

  private static long[] declared(Class<?> type) {
    boolean normal = false;
    for (Class<?> iface : type.getInterfaces()) {
      if (iface.getName().equals(decider.detachedKeyName)) {
        return decider.coverage(type);
      }
      normal |= iface.getName().equals(decider.keyName);
    }
    if (!normal) {
      return new long[0];
    }
    long[] result = decider.coverage(type).clone();
    long[] inherited = decider.coverage(type.getSuperclass());
    for (int i = 0; i < inherited.length; i++) {
      result[i] &= ~inherited[i];
    }
    return FieldInjectDecider.isEmpty(result) ? new long[0] : result;
  }

  private static long word(long[] bits) {
    return bits.length == 0 ? 0 : bits[0];
  }
}
