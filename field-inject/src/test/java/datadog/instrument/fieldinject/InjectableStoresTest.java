package datadog.instrument.fieldinject;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class InjectableStoresTest {
  @Test
  void storeOrdinalsAreDenseAndKeyed() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    input.put("key.First", values("value.First", "value.Second"));
    input.put("key.Second", values("value.Third"));
    InjectableStores stores = InjectableStores.snapshot(input);
    assertThat(stores.keyTypeCount()).isEqualTo(2);
    assertThat(stores.storeCount()).isEqualTo(3);
    assertThat(stores.keyTypes().apply("key/First")).isZero();
    assertThat(stores.keyTypes().apply("key/Second")).isEqualTo(1);
    assertThat(stores.storesForKeys(new long[] {1})).containsExactly(3);
    assertThat(stores.storesForKeys(new long[] {2})).containsExactly(4);
    assertThat(stores.storesForKeys(new long[] {3})).containsExactly(7);
    assertThat(stores.storesForKeys(new long[0])).isEmpty();
  }

  @Test
  void multipleStoresForSameKeyHaveDistinctOrdinals() {
    InjectableStores stores =
        InjectableStores.snapshot(
            Collections.singletonMap("key.Type", values("value.One", "value.Two")));
    assertThat(stores.keyTypeCount()).isEqualTo(1);
    assertThat(stores.storeCount()).isEqualTo(2);
    assertThat(stores.storesForKeys(new long[] {1})).containsExactly(3);
    assertThat(stores.storeId(0)).isNotEqualTo(stores.storeId(1));
  }

  @Test
  void serializableAsKeyType() {
    InjectableStores stores =
        InjectableStores.snapshot(
            Collections.singletonMap("java.io.Serializable", values("value.Type")));
    assertThat(stores.serializableOrdinal()).isZero();
    assertThat(stores.applicabilityBitCount()).isEqualTo(1);
    assertThat(stores.keyTypes().apply("java/io/Serializable")).isZero();
    assertThat(stores.storesForKeys(new long[] {1})).containsExactly(1);
  }

  @Test
  void serializableHasItsOwnOrdinal() {
    InjectableStores stores =
        InjectableStores.snapshot(Collections.singletonMap("key.Type", values("value.Type")));
    assertThat(stores.serializableOrdinal()).isEqualTo(1);
    assertThat(stores.applicabilityBitCount()).isEqualTo(2);
    assertThat(stores.keyTypes().apply("java/io/Serializable")).isEqualTo(1);
    assertThat(stores.storesForKeys(new long[] {2})).isEmpty();
  }

  @Test
  void callerMapIsNotRetained() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    Set<String> values = values("value.One");
    input.put("key.Type", values);
    InjectableStores stores = InjectableStores.snapshot(input);
    values.add("value.Two");
    input.clear();
    assertThat(stores.storeCount()).isEqualTo(1);
    assertThat(stores.keyTypeCount()).isEqualTo(1);
    assertThat(stores.storesForKeys(new long[] {1})).containsExactly(1);
    assertThat(stores.storeId(0)).isEqualTo(ObjectStoreIds.objectStoreId("key.Type", "value.One"));
  }

  @Test
  void emptyValueSetIsSkipped() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    input.put("key.Empty", Collections.emptySet());
    input.put("key.Type", values("value.Type"));
    InjectableStores stores = InjectableStores.snapshot(input);
    assertThat(stores.keyTypeCount()).isEqualTo(1);
    assertThat(stores.keyTypes().apply("key.Empty")).isEqualTo(-1);
    assertThat(stores.keyTypes().apply("key.Type")).isZero();
    InjectableStores empty = InjectableStores.snapshot(Collections.emptyMap());
    assertThat(empty.storeCount()).isZero();
    assertThat(empty.applicabilityBitCount()).isEqualTo(1);
  }

  @Test
  void storeIdsMatchObjectStoreOf() {
    InjectableStores stores =
        InjectableStores.snapshot(
            Collections.singletonMap(Key.class.getName(), values(String.class.getName())));
    assertThat(stores.storeId(0))
        .isEqualTo(ObjectStoreIds.objectStoreId(Key.class.getName(), String.class.getName()));
    assertThat(stores.keyTypes().apply(Key.class.getName().replace('.', '/'))).isZero();
  }

  @Test
  void bitsetsSpanSeveralWords() {
    Map<String, Set<String>> input = new LinkedHashMap<>();
    for (int i = 0; i < 130; i++) {
      input.put("key.Type" + i, values("value.Type"));
    }
    InjectableStores stores = InjectableStores.snapshot(input);
    assertThat(stores.storesForKeys(new long[] {1, 1, 2})).containsExactly(1, 1, 2);
    assertThat(stores.serializableOrdinal()).isEqualTo(130);
  }

  private static Set<String> values(String... names) {
    return new LinkedHashSet<>(Arrays.asList(names));
  }

  private static final class Key {}
}
