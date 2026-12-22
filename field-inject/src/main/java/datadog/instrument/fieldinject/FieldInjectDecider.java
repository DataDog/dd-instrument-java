/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import java.util.Arrays;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/** Computes store applicability and caches compact summaries on loaded classes. */
final class FieldInjectDecider {
  private final InjectableStores stores;
  final Predicate<String> ignoredTypes;
  final boolean bootEligible;
  final String keyClass;
  final String detachedKeyClass;
  final String keyName;
  final String detachedKeyName;

  private final ClassValue<InjectionState> states =
      new ClassValue<InjectionState>() {
        @Override
        protected InjectionState computeValue(Class<?> type) {
          Class<?> parent = type.getSuperclass();
          InjectionState inherited = parent == null ? InjectionState.EMPTY : of(parent);
          long[] applicable = applicable(type.getName(), parent, type.getInterfaces());
          if (isEmpty(applicable)) {
            return InjectionState.EMPTY;
          }
          if (applicable == inherited.applicable) {
            return inherited;
          }
          return new InjectionState(applicable, InjectionState.NO_BITS);
        }
      };

  FieldInjectDecider(
      InjectableStores stores,
      Predicate<String> ignoredTypes,
      boolean bootEligible,
      String keyClass) {
    this.stores = stores;
    this.ignoredTypes = ignoredTypes;
    this.bootEligible = bootEligible;
    this.keyClass = keyClass;
    this.detachedKeyClass = keyClass + "$Detached";
    this.keyName = keyClass.replace('/', '.');
    this.detachedKeyName = detachedKeyClass.replace('/', '.');
  }

  InjectionState of(Class<?> type) {
    return states.get(type);
  }

  long[] applicable(String internalName, @Nullable Class<?> superClass, Class<?>[] interfaces) {
    long[] result = superClass == null ? InjectionState.NO_BITS : of(superClass).applicable;
    for (Class<?> iface : interfaces) {
      result = union(result, of(iface).applicable);
    }
    int own = stores.keyTypes().apply(internalName);
    if (own >= 0 && !has(result, own)) {
      result = Arrays.copyOf(result, (stores.applicabilityBitCount() + 63) >>> 6);
      result[own >>> 6] |= 1L << own;
    }
    return result;
  }

  static boolean has(long[] bits, int ordinal) {
    return ordinal >= 0
        && (ordinal >>> 6) < bits.length
        && (bits[ordinal >>> 6] & (1L << ordinal)) != 0;
  }

  static boolean isEmpty(long[] bits) {
    for (long word : bits) {
      if (word != 0) {
        return false;
      }
    }
    return true;
  }

  private static long[] union(long[] left, long[] right) {
    if (left == right || right.length == 0) {
      return left;
    }
    if (left.length == 0) {
      return right;
    }
    for (int i = 0; i < right.length; i++) {
      if ((right[i] & ~(i < left.length ? left[i] : 0)) != 0) {
        long[] combined = Arrays.copyOf(left, Math.max(left.length, right.length));
        for (int j = i; j < right.length; j++) {
          combined[j] |= right[j];
        }
        return combined;
      }
    }
    return left;
  }
}
