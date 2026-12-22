/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreIds.objectStoreId;

import datadog.instrument.utils.ClassNameTrie;
import java.util.Map;
import java.util.Set;

/**
 * Immutable index of the object stores that may be injected as fields.
 *
 * <p>Key types get ordinals {@code 0..keyTypeCount()-1}, which are also their applicability bits.
 * {@code java.io.Serializable} gets ordinal {@link #serializableOrdinal()}: its own key ordinal
 * when it is a configured key type, otherwise the extra bit {@code keyTypeCount()}. Store ordinals
 * are grouped by key ordinal, so each key's stores are the contiguous range {@code
 * firstStore[k]..firstStore[k+1]-1}.
 */
final class InjectableStores {

  private static final String SERIALIZABLE = "java.io.Serializable";

  private final ClassNameTrie keyTypes;
  private final int keyTypeCount;
  private final int serializableOrdinal;
  private final int[] firstStore;
  private final int[] storeIds;

  private InjectableStores(
      ClassNameTrie keyTypes,
      int keyTypeCount,
      int serializableOrdinal,
      int[] firstStore,
      int[] storeIds) {
    this.keyTypes = keyTypes;
    this.keyTypeCount = keyTypeCount;
    this.serializableOrdinal = serializableOrdinal;
    this.firstStore = firstStore;
    this.storeIds = storeIds;
  }

  /**
   * Builds an immutable snapshot of the given stores; the map and its sets are not retained.
   *
   * @param stores key type name to value type names, in {@link Class#getName()} form
   * @return the store index
   */
  static InjectableStores snapshot(Map<String, Set<String>> stores) {
    int keyTypeCount = 0;
    int storeCount = 0;
    for (Set<String> valueTypes : stores.values()) {
      int size = valueTypes.size();
      if (size > 0) {
        keyTypeCount++;
        storeCount += size;
      }
    }

    ClassNameTrie.Builder keyTypes = new ClassNameTrie.Builder();
    int[] firstStore = new int[keyTypeCount + 1];
    int[] storeIds = new int[storeCount];
    int serializableOrdinal = -1;

    int keyOrdinal = 0;
    int storeOrdinal = 0;
    for (Map.Entry<String, Set<String>> entry : stores.entrySet()) {
      Set<String> valueTypes = entry.getValue();
      if (valueTypes.isEmpty()) {
        continue;
      }
      String keyType = entry.getKey();
      keyTypes.put(keyType, keyOrdinal);
      if (SERIALIZABLE.equals(keyType)) {
        serializableOrdinal = keyOrdinal;
      }
      firstStore[keyOrdinal++] = storeOrdinal;
      for (String valueType : valueTypes) {
        storeIds[storeOrdinal++] = objectStoreId(keyType, valueType);
      }
    }
    firstStore[keyOrdinal] = storeOrdinal;

    if (serializableOrdinal < 0) {
      serializableOrdinal = keyTypeCount;
      keyTypes.put(SERIALIZABLE, serializableOrdinal);
    }

    return new InjectableStores(
        keyTypes.buildTrie(), keyTypeCount, serializableOrdinal, firstStore, storeIds);
  }

  /** Number of configured key types. */
  int keyTypeCount() {
    return keyTypeCount;
  }

  /** Number of configured stores. */
  int storeCount() {
    return storeIds.length;
  }

  /** Maps key type names (dotted or internal form) and {@code java/io/Serializable} to ordinals. */
  ClassNameTrie keyTypes() {
    return keyTypes;
  }

  /** Applicability bit used for {@code java/io/Serializable}. */
  int serializableOrdinal() {
    return serializableOrdinal;
  }

  /** Number of applicability bits: key types plus {@code Serializable} unless it is a key type. */
  int applicabilityBitCount() {
    return serializableOrdinal < keyTypeCount ? keyTypeCount : keyTypeCount + 1;
  }

  /**
   * Selects the stores of every applicable key type.
   *
   * @param applicableBits applicability bits, indexed by key ordinal
   * @return store-ordinal bits
   */
  long[] storesForKeys(long[] applicableBits) {
    long[] selected = new long[(storeIds.length + 63) >>> 6];
    int limit = Math.min(keyTypeCount, applicableBits.length << 6);
    for (int k = 0; k < limit; k++) {
      if ((applicableBits[k >>> 6] & (1L << k)) != 0) {
        for (int s = firstStore[k], end = firstStore[k + 1]; s < end; s++) {
          selected[s >>> 6] |= 1L << s;
        }
      }
    }
    return selected;
  }

  /**
   * Returns the packed {@link ObjectStore} id for the given store ordinal.
   *
   * @param storeOrdinal the store ordinal
   * @return the packed store id
   */
  int storeId(int storeOrdinal) {
    return storeIds[storeOrdinal];
  }
}
