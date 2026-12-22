/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import javax.annotation.Nullable;

/** Observes class definitions before they happen; see {@link ClassPreloader}. */
public interface ClassDefinitionListener {

  /**
   * Called before a class is defined.
   *
   * @param loader the defining class-loader
   * @param access the class-file access flags of the class
   * @param className the internal name of the class
   * @param superClass the loaded superclass
   * @param interfaces the loaded direct interfaces
   * @return an opaque payload to hand over to transformers of the class
   */
  @Nullable
  Object beforeDefine(
      ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces);
}
