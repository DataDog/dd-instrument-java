/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import datadog.instrument.utils.ClassNameTrie;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/**
 * Decides which stores get injected fields, memoising the {@link InjectionState} of each class.
 *
 * <p>Only {@link Class#getName()}, {@link Class#getSuperclass()} and {@link Class#getInterfaces()}
 * are used on classes: no member reflection and no class loading.
 */
final class FieldInjectDecider {

  private final InjectableStores stores;
  private final ClassNameTrie keyTypes;
  private final int words;

  final Predicate<String> ignoredTypes;
  final boolean bootEligible;

  /** Internal name of the selected {@code KeyWithValue} marker. */
  final String keyClass;

  /** Internal name of the selected {@code KeyWithValue$Detached} marker. */
  final String detachedClass;

  /** Dotted name of the selected {@code KeyWithValue} marker. */
  final String keyClassName;

  /** Dotted name of the selected {@code KeyWithValue$Detached} marker. */
  final String detachedClassName;

  private final ClassValue<InjectionState> states =
      new ClassValue<InjectionState>() {
        @Override
        protected InjectionState computeValue(Class<?> type) {
          return compute(type);
        }
      };

  /**
   * @param stores the injectable stores
   * @param ignoredTypes internal names of classes that must not be injected
   * @param bootEligible whether boot classes may be injected
   * @param keyClass internal name of the selected {@code KeyWithValue} marker
   */
  FieldInjectDecider(
      InjectableStores stores,
      Predicate<String> ignoredTypes,
      boolean bootEligible,
      String keyClass) {
    this.stores = stores;
    this.keyTypes = stores.keyTypes();
    this.words = (stores.applicabilityBitCount() + 63) >>> 6;
    this.ignoredTypes = ignoredTypes;
    this.bootEligible = bootEligible;
    this.keyClass = keyClass;
    this.detachedClass = keyClass + "$Detached";
    this.keyClassName = keyClass.replace('/', '.');
    this.detachedClassName = detachedClass.replace('/', '.');
  }

  /**
   * Returns the memoised state of a loaded class.
   *
   * @param type the class
   * @return its injection state
   */
  InjectionState of(Class<?> type) {
    return states.get(type);
  }

  /**
   * Returns the applicable key types of a class that is not yet defined. The result is not cached.
   *
   * @param internalName the class's internal name
   * @param superClass the superclass; {@code null} if none
   * @param interfaces the directly implemented interfaces
   * @return key-type ordinal bits (never mutate: it may be a parent's array)
   */
  long[] applicable(String internalName, @Nullable Class<?> superClass, Class<?>[] interfaces) {
    long[] applicable =
        superClass != null ? of(superClass).applicable : InjectionState.EMPTY.applicable;
    for (Class<?> iface : interfaces) {
      applicable = union(applicable, of(iface).applicable);
    }
    return withOrdinal(applicable, keyTypes.apply(internalName));
  }

  private InjectionState compute(Class<?> type) {
    Class<?> superClass = type.getSuperclass();
    InjectionState superState = superClass != null ? of(superClass) : InjectionState.EMPTY;
    long[] applicable = superState.applicable;
    for (Class<?> iface : type.getInterfaces()) {
      applicable = union(applicable, of(iface).applicable);
    }
    applicable = withOrdinal(applicable, keyTypes.apply(type.getName()));
    if (applicable == superState.applicable) {
      return superState;
    }
    return new InjectionState(applicable, superState.coverage);
  }

  /** Returns {@code bits} with the ordinal set, copying only when the bit is not already set. */
  private long[] withOrdinal(long[] bits, int ordinal) {
    if (ordinal < 0 || has(bits, ordinal)) {
      return bits;
    }
    long[] result = bits.length == 0 ? new long[words] : bits.clone();
    result[ordinal >>> 6] |= 1L << ordinal;
    return result;
  }

  /** Returns the union, reusing either array when it already contains the other. */
  private static long[] union(long[] acc, long[] add) {
    if (add.length == 0 || add == acc) {
      return acc;
    }
    if (acc.length == 0) {
      return add;
    }
    long[] result = acc;
    for (int i = 0; i < add.length; i++) {
      if ((add[i] & ~acc[i]) != 0) {
        if (result == acc) {
          result = acc.clone();
        }
        result[i] |= add[i];
      }
    }
    return result;
  }

  /**
   * @param bits the bitset
   * @param ordinal the bit
   * @return {@code true} if the bit is set
   */
  static boolean has(long[] bits, int ordinal) {
    int word = ordinal >>> 6;
    return word < bits.length && (bits[word] & (1L << ordinal)) != 0;
  }

  /**
   * @param bits the bitset
   * @return {@code true} if no bit is set
   */
  static boolean isEmpty(long[] bits) {
    for (long word : bits) {
      if (word != 0) {
        return false;
      }
    }
    return true;
  }
}
