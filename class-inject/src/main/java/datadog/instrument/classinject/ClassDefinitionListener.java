/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import javax.annotation.Nullable;

/** Observes a class definition after all its parents load, before transformer callbacks run. */
@FunctionalInterface
public interface ClassDefinitionListener {
  /**
   * Observes the class-file flags and internal name of a class and its loaded parents. This runs
   * outside transformers and only after every parent preloaded. Failures are swallowed and an
   * incomplete context is published instead. Returned payloads are handed to transformers through
   * {@link ClassDefinitionContext#take} and must not retain classes or class loaders.
   *
   * @param loader defining loader
   * @param access class-file access flags
   * @param className internal class name
   * @param superClass loaded superclass, or {@code null} when there is none
   * @param interfaces loaded direct interfaces
   * @return a consumer-defined payload, which must not retain classes or loaders
   */
  @Nullable
  Object beforeDefine(
      ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces);
}
