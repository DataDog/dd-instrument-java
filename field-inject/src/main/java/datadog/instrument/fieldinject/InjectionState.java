/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

/**
 * Immutable field-injection state of a class: which key types it is applicable to and which stores
 * have a field at or above it. Instances and arrays are shared, so the arrays must never be
 * mutated.
 */
final class InjectionState {

  private static final long[] NO_BITS = {};

  /** State with no applicable key types and no coverage. */
  static final InjectionState EMPTY = new InjectionState(NO_BITS, NO_BITS);

  /** Key-type ordinal bits, plus the {@code Serializable} bit. */
  final long[] applicable;

  /** Store-ordinal bits for stores with a field at or above the class. */
  final long[] coverage;

  InjectionState(long[] applicable, long[] coverage) {
    this.applicable = applicable;
    this.coverage = coverage;
  }
}
