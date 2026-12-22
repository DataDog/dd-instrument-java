package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreIds.objectStoreId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class InjectableStoresTest {

  static final class NestedKey {}

  static final class NestedValue {}

  private static Set<String> set(String... names) {
    return new LinkedHashSet<>(Arrays.asList(names));
  }

  private static long[] bits(int... ordinals) {
    int max = 0;
    for (int o : ordinals) {
      max = Math.max(max, o);
    }
    long[] bits = new long[(max >>> 6) + 1];
    for (int o : ordinals) {
      bits[o >>> 6] |= 1L << o;
    }
    return bits;
  }

  private static boolean hasBit(long[] bits, int ordinal) {
    return (ordinal >>> 6) < bits.length && (bits[ordinal >>> 6] & (1L << ordinal)) != 0;
  }

  @Test
  void storeOrdinalsAreDenseAndKeyed() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("test.KeyA", set("test.Value1"));
    stores.put("test.KeyB", set("test.Value2", "test.Value3"));
    stores.put("test.KeyC", set("test.Value1"));
    InjectableStores registry = InjectableStores.snapshot(stores);

    assertEquals(3, registry.keyTypeCount());
    assertEquals(4, registry.storeCount());
    assertEquals(4, registry.applicabilityBitCount());
    assertEquals(3, registry.serializableOrdinal());

    int a = registry.keyTypes().apply("test/KeyA");
    int b = registry.keyTypes().apply("test.KeyB");
    int c = registry.keyTypes().apply("test/KeyC");
    assertEquals(new HashSet<>(Arrays.asList(0, 1, 2)), new HashSet<>(Arrays.asList(a, b, c)));

    // each key's stores, selected by its applicability bit, are exactly its own
    long[] storesForB = registry.storesForKeys(bits(b));
    int selected = 0;
    for (int s = 0; s < registry.storeCount(); s++) {
      if (hasBit(storesForB, s)) {
        selected++;
        int id = registry.storeId(s);
        assertTrue(
            id == objectStoreId("test.KeyB", "test.Value2")
                || id == objectStoreId("test.KeyB", "test.Value3"));
      }
    }
    assertEquals(2, selected);

    // all keys together select all stores
    long[] all = registry.storesForKeys(bits(a, b, c));
    for (int s = 0; s < registry.storeCount(); s++) {
      assertTrue(hasBit(all, s));
    }

    // the serializable bit alone selects nothing when Serializable is not a key
    long[] none = registry.storesForKeys(bits(registry.serializableOrdinal()));
    for (int s = 0; s < registry.storeCount(); s++) {
      assertTrue(!hasBit(none, s));
    }
  }

  @Test
  void multipleStoresForSameKeyHaveDistinctOrdinals() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("test.Key", set("test.Value1", "test.Value2"));
    InjectableStores registry = InjectableStores.snapshot(stores);

    assertEquals(1, registry.keyTypeCount());
    assertEquals(2, registry.storeCount());
    assertNotEquals(registry.storeId(0), registry.storeId(1));

    long[] selected = registry.storesForKeys(bits(registry.keyTypes().apply("test.Key")));
    assertTrue(hasBit(selected, 0));
    assertTrue(hasBit(selected, 1));
  }

  @Test
  void serializableAsKeyType() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("test.Key", set("test.Value"));
    stores.put("java.io.Serializable", set("test.Value"));
    InjectableStores registry = InjectableStores.snapshot(stores);

    assertEquals(2, registry.keyTypeCount());
    assertEquals(registry.keyTypeCount(), registry.applicabilityBitCount());
    int serializable = registry.keyTypes().apply("java/io/Serializable");
    assertEquals(serializable, registry.serializableOrdinal());
    assertTrue(serializable < registry.keyTypeCount());

    long[] selected = registry.storesForKeys(bits(serializable));
    int count = 0;
    for (int s = 0; s < registry.storeCount(); s++) {
      if (hasBit(selected, s)) {
        count++;
        assertEquals(objectStoreId("java.io.Serializable", "test.Value"), registry.storeId(s));
      }
    }
    assertEquals(1, count);
  }

  @Test
  void serializableHasItsOwnOrdinal() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("test.KeyA", set("test.Value"));
    stores.put("test.KeyB", set("test.Value"));
    InjectableStores registry = InjectableStores.snapshot(stores);

    assertEquals(2, registry.keyTypeCount());
    assertEquals(3, registry.applicabilityBitCount());
    assertEquals(2, registry.serializableOrdinal());
    assertEquals(2, registry.keyTypes().apply("java/io/Serializable"));
    assertEquals(2, registry.keyTypes().apply("java.io.Serializable"));
  }

  @Test
  void callerMapIsNotRetained() {
    Set<String> values = set("test.Value");
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("test.Key", values);
    InjectableStores registry = InjectableStores.snapshot(stores);

    values.add("test.Other");
    stores.put("test.Another", set("test.Value"));

    assertEquals(1, registry.keyTypeCount());
    assertEquals(1, registry.storeCount());
    assertEquals(-1, registry.keyTypes().apply("test.Another"));
    assertEquals(objectStoreId("test.Key", "test.Value"), registry.storeId(0));
  }

  @Test
  void emptyValueSetIsSkipped() {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put("test.Empty", set());
    stores.put("test.Key", set("test.Value"));
    InjectableStores registry = InjectableStores.snapshot(stores);

    assertEquals(1, registry.keyTypeCount());
    assertEquals(1, registry.storeCount());
    assertEquals(2, registry.applicabilityBitCount());
    assertEquals(-1, registry.keyTypes().apply("test.Empty"));
    assertEquals(0, registry.keyTypes().apply("test.Key"));
    assertArrayEquals(
        registry.storesForKeys(bits(0)), registry.storesForKeys(bits(0, 1)), "only key 0 counts");
  }

  @Test
  void storeIdsMatchObjectStoreOf() throws ReflectiveOperationException {
    Map<String, Set<String>> stores = new LinkedHashMap<>();
    stores.put(NestedKey.class.getName(), set(NestedValue.class.getName()));
    InjectableStores registry = InjectableStores.snapshot(stores);

    assertEquals(
        objectStoreId(NestedKey.class.getName(), NestedValue.class.getName()), registry.storeId(0));
    Field storeId = ObjectStore.class.getDeclaredField("storeId");
    storeId.setAccessible(true);
    assertEquals(
        storeId.getInt(ObjectStore.of(NestedKey.class, NestedValue.class)), registry.storeId(0));
  }
}
