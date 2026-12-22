/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

/**
 * Immutable applicability and actual field coverage of a loaded class. Arrays are shared read-only.
 */
final class InjectionState {
  static final long[] NO_BITS = new long[0];
  static final InjectionState EMPTY = new InjectionState(NO_BITS, NO_BITS);

  final long[] applicable;
  final long[] coverage;

  InjectionState(long[] applicable, long[] coverage) {
    this.applicable = applicable;
    this.coverage = coverage;
  }
}
