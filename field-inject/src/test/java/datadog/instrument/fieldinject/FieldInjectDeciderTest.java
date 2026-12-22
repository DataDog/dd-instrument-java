package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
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

  static class Plain {}

  static class Parent implements Runnable {
    @Override
    public void run() {}
  }

  static class Child extends Parent {}
}
