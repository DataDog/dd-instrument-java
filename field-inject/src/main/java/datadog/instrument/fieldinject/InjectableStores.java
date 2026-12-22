/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import datadog.instrument.utils.ClassNameTrie;
import java.util.Map;
import java.util.Set;

/** Immutable store index, with contiguous store ranges for each key-type ordinal. */
final class InjectableStores {
  private static final long[] NO_STORES = new long[0];

  private final ClassNameTrie keyTypes;
  private final int[] firstStore;
  private final int[] storeIds;
  private final int serializableOrdinal;

  private InjectableStores(
      ClassNameTrie keyTypes, int[] firstStore, int[] storeIds, int serializableOrdinal) {
    this.keyTypes = keyTypes;
    this.firstStore = firstStore;
    this.storeIds = storeIds;
    this.serializableOrdinal = serializableOrdinal;
  }

  static InjectableStores snapshot(Map<String, Set<String>> stores) {
    int keyCount = 0;
    int storeCount = 0;
    for (Set<String> values : stores.values()) {
      if (!values.isEmpty()) {
        keyCount++;
        storeCount += values.size();
      }
    }
    ClassNameTrie.Builder names = new ClassNameTrie.Builder();
    int[] firstStore = new int[keyCount + 1];
    int[] ids = new int[storeCount];
    int serializable = keyCount;
    int key = 0;
    int store = 0;
    for (Map.Entry<String, Set<String>> entry : stores.entrySet()) {
      if (entry.getValue().isEmpty()) {
        continue;
      }
      String name = entry.getKey();
      names.put(name, key);
      if ("java.io.Serializable".equals(name)) {
        serializable = key;
      }
      firstStore[key++] = store;
      for (String value : entry.getValue()) {
        ids[store++] = ObjectStoreIds.objectStoreId(name, value);
      }
    }
    firstStore[keyCount] = storeCount;
    if (serializable == keyCount) {
      names.put("java/io/Serializable", serializable);
    }
    return new InjectableStores(names.buildTrie(), firstStore, ids, serializable);
  }

  int keyTypeCount() {
    return firstStore.length - 1;
  }

  int storeCount() {
    return storeIds.length;
  }

  ClassNameTrie keyTypes() {
    return keyTypes;
  }

  int serializableOrdinal() {
    return serializableOrdinal;
  }

  int applicabilityBitCount() {
    return Math.max(keyTypeCount(), serializableOrdinal + 1);
  }

  int storeId(int storeOrdinal) {
    return storeIds[storeOrdinal];
  }

  long[] storesForKeys(long[] applicableBits) {
    long[] result = NO_STORES;
    for (int key = 0; key < keyTypeCount(); key++) {
      if ((key >>> 6) < applicableBits.length && (applicableBits[key >>> 6] & (1L << key)) != 0) {
        if (result.length == 0) {
          result = new long[(storeCount() + 63) >>> 6];
        }
        for (int store = firstStore[key]; store < firstStore[key + 1]; store++) {
          result[store >>> 6] |= 1L << store;
        }
      }
    }
    return result;
  }
}
