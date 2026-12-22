/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

/** Immutable decision about which store fields to inject into a class being defined. */
final class InjectDecision {

  /** Store-ordinal bits of the stores that get a field in this class; never mutate. */
  final long[] declared;

  /**
   * Whether the superclass has store fields, so accessors delegate unknown ids to {@code super}.
   */
  final boolean delegateToSuper;

  /** Whether this was decided without knowing the superclass's fields. */
  final boolean detached;

  /** Whether the class is (or may be) serializable, so its default UID must be preserved. */
  final boolean serializable;

  InjectDecision(long[] declared, boolean delegateToSuper, boolean detached, boolean serializable) {
    this.declared = declared;
    this.delegateToSuper = delegateToSuper;
    this.detached = detached;
    this.serializable = serializable;
  }
}
