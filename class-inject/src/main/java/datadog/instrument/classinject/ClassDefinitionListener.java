/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import javax.annotation.Nullable;

/** Observes a class definition before its transformer callbacks run. */
@FunctionalInterface
public interface ClassDefinitionListener {
  /**
   * Observes the class-file flags and internal name of a class and its loaded parents.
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
