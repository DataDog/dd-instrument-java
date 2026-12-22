package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classmatch.ClassFile;
import java.io.ByteArrayInputStream;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class FieldInjectDeciderTest {
  private static final String LOCAL_KEY = "datadog/instrument/fieldinject/KeyWithValue";

  private static InjectableStores stores() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    for (String name :
        new String[] {
          "java.lang.Runnable",
          "java.util.AbstractMap",
          "java.io.Serializable",
          "java.lang.AutoCloseable"
        }) {
      input.put(name, Collections.singleton("value.Type"));
    }
    return InjectableStores.snapshot(input);
  }

  @Test
  void matchesIsAssignableFromByName() throws Exception {
    InjectableStores stores = stores();
    FieldInjectDecider decider = new FieldInjectDecider(stores, name -> false, false, LOCAL_KEY);
    for (Class<?> type :
        new Class<?>[] {
          Object.class,
          String.class,
          Thread.class,
          FutureTask.class,
          AbstractMap.class,
          HashMap.class,
          ArrayList.class,
          ByteArrayInputStream.class,
          Runnable.class
        }) {
      for (String key :
          new String[] {
            "java.lang.Runnable",
            "java.util.AbstractMap",
            "java.io.Serializable",
            "java.lang.AutoCloseable"
          }) {
        assertThat(
                FieldInjectDecider.has(decider.of(type).applicable, stores.keyTypes().apply(key)))
            .as("%s assignable to %s", type.getName(), key)
            .isEqualTo(Class.forName(key).isAssignableFrom(type));
      }
      assertThat(decider.of(type).coverage).isEmpty();
    }
  }

  @Test
  void sharesInstancesWithSuperclass() {
    FieldInjectDecider decider = new FieldInjectDecider(stores(), name -> false, false, LOCAL_KEY);
    assertThat(decider.of(Plain.class)).isSameAs(InjectionState.EMPTY);
    assertThat(decider.of(Child.class)).isSameAs(decider.of(Parent.class));
    assertThat(decider.of(Child.class)).isSameAs(decider.of(Child.class));
  }

  @Test
  void headerFormMatchesDefinedForm() {
    FieldInjectDecider decider = new FieldInjectDecider(stores(), name -> false, false, LOCAL_KEY);
    for (Class<?> type :
        new Class<?>[] {Parent.class, Child.class, HashMap.class, Runnable.class}) {
      assertThat(
              decider.applicable(
                  type.getName().replace('.', '/'), type.getSuperclass(), type.getInterfaces()))
          .containsExactly(decider.of(type).applicable);
    }
  }

  @Test
  void combinesSeveralBitsetWordsWithoutMutatingParents() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    for (int i = 0; i < 65; i++) {
      input.put("key.Type" + i, Collections.singleton("value.Type"));
    }
    input.put(Runnable.class.getName(), Collections.singleton("value.Type"));
    FieldInjectDecider decider =
        new FieldInjectDecider(InjectableStores.snapshot(input), name -> false, false, LOCAL_KEY);
    long[] parent = decider.of(Parent.class).applicable;
    long[] combined = decider.applicable("key/Type0", Parent.class, new Class<?>[0]);
    assertThat(FieldInjectDecider.has(parent, 65)).isTrue();
    assertThat(FieldInjectDecider.has(parent, 0)).isFalse();
    assertThat(FieldInjectDecider.has(combined, 0)).isTrue();
    assertThat(FieldInjectDecider.has(combined, 65)).isTrue();
    assertThat(decider.applicable("unknown/Child", Parent.class, new Class<?>[0])).isSameAs(parent);
  }

  @Test
  void bootEligibilityIsConsistentOnBothPaths() {
    byte[] bytes = HierarchyFixtures.type("java/lang/Runnable", ACC_PUBLIC, "java/lang/Object");
    for (boolean eligible : new boolean[] {false, true}) {
      FieldInjectDecider decider =
          new FieldInjectDecider(stores(), n -> false, eligible, LOCAL_KEY);
      assertThat(
              !FieldInjectDecider.isEmpty(
                  decider.decide(
                      null, ACC_PUBLIC, "java/lang/Runnable", Object.class, new Class<?>[0])))
          .isEqualTo(eligible);
      assertThat(decider.decideIncomplete(null, ClassFile.header(bytes)) != null)
          .isEqualTo(eligible);
    }
  }

  @Test
  void unreadableParentPreservesUidWithoutGrantingSerializableStore() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    input.put("java.lang.Runnable", Collections.singleton("value.Run"));
    input.put("java.io.Serializable", Collections.singleton("value.Serial"));
    FieldInjectDecider decider =
        new FieldInjectDecider(InjectableStores.snapshot(input), n -> false, false, LOCAL_KEY);
    HierarchyFixtures.Loader loader = HierarchyFixtures.loader(Collections.emptyMap());
    byte[] bytes =
        HierarchyFixtures.type("missing/Child", ACC_PUBLIC, "missing/Parent", "java/lang/Runnable");
    InjectDecision result = decider.decideIncomplete(loader, ClassFile.header(bytes));
    assertThat(result.declared).containsExactly(1);
    assertThat(result.serializable).isTrue();
    assertThat(result.detached).isTrue();
    assertThat(result.delegateToSuper).isFalse();
    decider.decideIncomplete(loader, ClassFile.header(bytes));
    assertThat(loader.resourceReads.get("missing/Parent.class")).isEqualTo(1);
  }

  @Test
  void ignorePredicateIsOnlyConsultedForApplicableKeys() {
    AtomicInteger calls = new AtomicInteger();
    FieldInjectDecider decider =
        new FieldInjectDecider(
            stores(),
            n -> {
              calls.incrementAndGet();
              return true;
            },
            false,
            LOCAL_KEY);
    ClassLoader loader = getClass().getClassLoader();
    assertThat(decider.decide(loader, ACC_PUBLIC, "unmatched/Plain", Object.class, new Class<?>[0]))
        .isEmpty();
    assertThat(calls.get()).isZero();
    assertThat(
            decider.decide(
                loader,
                ACC_PUBLIC,
                "ignored/Matched",
                Object.class,
                new Class<?>[] {Runnable.class}))
        .isEmpty();
    assertThat(calls.get()).isEqualTo(1);
  }

  static class Plain {}

  static class Parent implements Runnable {
    @Override
    public void run() {}
  }

  static class Child extends Parent {}
}
