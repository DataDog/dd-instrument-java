/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

/** Everything the bytecode patch needs; contains no class or loader references. */
final class InjectDecision {
  final long[] declared;
  final boolean delegateToSuper;
  final boolean detached;
  final boolean serializable;

  InjectDecision(long[] declared, boolean delegateToSuper, boolean detached, boolean serializable) {
    this.declared = declared;
    this.delegateToSuper = delegateToSuper;
    this.detached = detached;
    this.serializable = serializable;
  }
}
