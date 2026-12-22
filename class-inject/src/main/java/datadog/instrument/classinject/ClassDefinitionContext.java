/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import datadog.instrument.utils.ClassLoaderIndex;
import java.util.Arrays;
import javax.annotation.Nullable;

/** A compact, same-thread handoff from the definition hook to a transformer. */
public final class ClassDefinitionContext {
  private static final ThreadLocal<State> STATE = ThreadLocal.withInitial(State::new);

  private final int loaderKeyId;
  private final String className;
  @Nullable private final String superName;
  private final String[] interfaces;
  @Nullable private final Object payload;
  private final boolean complete;

  ClassDefinitionContext(
      int loaderKeyId,
      String className,
      @Nullable String superName,
      String[] interfaces,
      @Nullable Object payload,
      boolean complete) {
    this.loaderKeyId = loaderKeyId;
    this.className = className;
    this.superName = superName;
    this.interfaces = interfaces;
    this.payload = payload;
    this.complete = complete;
  }

  /**
   * @return the defining loader's unique, non-retaining key id
   */
  public int loaderKeyId() {
    return loaderKeyId;
  }

  /**
   * @return the class's internal name
   */
  public String className() {
    return className;
  }

  /**
   * @return the superclass's internal name, or {@code null} when there is none
   */
  @Nullable
  public String superName() {
    return superName;
  }

  /**
   * @return the direct interface names; the shared array must not be mutated
   */
  public String[] interfaces() {
    return interfaces;
  }

  /**
   * @return the listener's payload, which must not retain classes or loaders
   */
  @Nullable
  public Object payload() {
    return payload;
  }

  /**
   * @return whether every parent loaded and the listener returned normally
   */
  public boolean complete() {
    return complete;
  }

  /**
   * Takes the newest matching context and discards entries above it. A miss changes nothing.
   *
   * @param loader defining loader
   * @param internalName class name from the transformer callback
   * @return the matching context, or {@code null} when the definition bypassed the hook
   */
  @Nullable
  public static ClassDefinitionContext take(@Nullable ClassLoader loader, String internalName) {
    State state = state();
    int keyId = ClassLoaderIndex.getClassLoaderKeyId(loader);
    for (int i = state.pendingSize - 1; i >= 0; i--) {
      ClassDefinitionContext context = state.pending[i];
      if (context.loaderKeyId == keyId && context.className.equals(internalName)) {
        Arrays.fill(state.pending, i, state.pendingSize, null);
        state.pendingSize = i;
        return context;
      }
    }
    return null;
  }

  /**
   * Enters a hierarchy operation, sharing cycle detection with the preloader.
   *
   * @param loader loader identity for the operation
   * @param internalName class being visited
   * @return {@code false} when the same loader and name are already active on this thread
   */
  public static boolean enter(@Nullable ClassLoader loader, String internalName) {
    return state().enter(loader, internalName);
  }

  /** Leaves the most recent successful {@link #enter}; always call in {@code finally}. */
  public static void exit() {
    state().exit();
  }

  static State state() {
    return STATE.get();
  }

  static final class State {
    private final ClassDefinitionContext[] pending = new ClassDefinitionContext[4];
    private int pendingSize;
    private ClassLoader[] activeLoaders = new ClassLoader[8];
    private String[] activeNames = new String[8];
    private int activeSize;

    boolean enter(@Nullable ClassLoader loader, String name) {
      for (int i = 0; i < activeSize; i++) {
        if (activeLoaders[i] == loader && name.equals(activeNames[i])) {
          return false;
        }
      }
      if (activeSize == activeNames.length) {
        activeLoaders = Arrays.copyOf(activeLoaders, activeSize * 2);
        activeNames = Arrays.copyOf(activeNames, activeSize * 2);
      }
      activeLoaders[activeSize] = loader;
      activeNames[activeSize++] = name;
      return true;
    }

    void exit() {
      int index = --activeSize;
      activeLoaders[index] = null;
      activeNames[index] = null;
    }

    void push(ClassDefinitionContext context) {
      if (pendingSize == pending.length) {
        System.arraycopy(pending, 1, pending, 0, pendingSize - 1);
        pendingSize--;
      }
      pending[pendingSize++] = context;
    }
  }
}
