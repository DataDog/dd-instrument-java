/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import datadog.instrument.utils.ClassLoaderIndex;
import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * What {@link ClassPreloader} learned about a class just before it was defined, handed over to the
 * transformers of that class on the same thread via {@link #take}.
 *
 * <p>Holds no {@link ClassLoader} or {@link Class} references, so a context that is never taken
 * can't keep a class-loader alive.
 */
public final class ClassDefinitionContext {

  /** Pending contexts per thread; pushing onto a full stack overwrites the oldest entry. */
  static final int MAX_PENDING = 4;

  /** Maximum parents per thread remembered as having failed to preload (a power of two). */
  static final int MAX_FAILED = 8;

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
   * Returns the key-id of the defining class-loader.
   *
   * @return the {@link ClassLoaderIndex} key-id of the defining class-loader
   */
  public int loaderKeyId() {
    return loaderKeyId;
  }

  /**
   * Returns the internal name of the class.
   *
   * @return the internal name of the class
   */
  public String className() {
    return className;
  }

  /**
   * Returns the internal name of the superclass.
   *
   * @return the internal name of the superclass; {@code null} if there is none
   */
  @Nullable
  public String superName() {
    return superName;
  }

  /**
   * Returns the internal names of the direct interfaces; the array is shared, don't mutate it.
   *
   * @return the internal names of the direct interfaces
   */
  public String[] interfaces() {
    return interfaces;
  }

  /**
   * Returns the payload of the {@link ClassDefinitionListener}.
   *
   * @return the listener's payload; {@code null} if it returned none or was not called
   */
  @Nullable
  public Object payload() {
    return payload;
  }

  /**
   * Returns whether every parent was preloaded and the listener was called without failing.
   *
   * @return {@code true} if every parent preloaded and the listener completed normally
   */
  public boolean complete() {
    return complete;
  }

  /**
   * Takes the pending context for the given class from the current thread. Searches the thread's
   * pending contexts from the most recent; a match is removed along with every newer (stale)
   * context. If there's no match the pending contexts are left alone.
   *
   * @param loader the defining class-loader
   * @param internalName the internal name of the class
   * @return the matching context; {@code null} if there is none
   */
  @Nullable
  public static ClassDefinitionContext take(@Nullable ClassLoader loader, String internalName) {
    return STATE.get().take(ClassLoaderIndex.getClassLoaderKeyId(loader), internalName);
  }

  /**
   * Marks the given class as in progress on the current thread, unless it already is.
   *
   * @param loader the class-loader
   * @param internalName the internal name of the class
   * @return {@code true} if the class is now marked; {@code false} if it was already in progress
   *     (nothing is marked, so don't call {@link #exit})
   */
  public static boolean enter(@Nullable ClassLoader loader, String internalName) {
    return STATE.get().enter(loader, internalName);
  }

  /** Unmarks the class most recently marked on the current thread by {@link #enter}. */
  public static void exit() {
    STATE.get().exit();
  }

  static final ThreadLocal<State> STATE =
      new ThreadLocal<State>() {
        @Override
        protected State initialValue() {
          return new State();
        }
      };

  /** Per-thread pending contexts and in-progress (active) frames. */
  static final class State {
    // bounded ring of pending contexts; pendingTop is the most recent entry
    private final ClassDefinitionContext[] pending = new ClassDefinitionContext[MAX_PENDING];
    private int pendingTop = MAX_PENDING - 1;
    private int pendingSize;

    // active frames, grown on demand; frames hold the real loader so lookups can't miss
    private ClassLoader[] activeLoaders = new ClassLoader[8];
    private String[] activeNames = new String[8];
    private int activeDepth;

    void push(ClassDefinitionContext context) {
      pendingTop = (pendingTop + 1) & (MAX_PENDING - 1);
      pending[pendingTop] = context;
      if (pendingSize < MAX_PENDING) {
        pendingSize++;
      }
    }

    @Nullable
    ClassDefinitionContext take(int loaderKeyId, String internalName) {
      for (int i = 0; i < pendingSize; i++) {
        int slot = (pendingTop - i) & (MAX_PENDING - 1);
        ClassDefinitionContext context = pending[slot];
        if (context.loaderKeyId == loaderKeyId && context.className.equals(internalName)) {
          // pop the match and every newer entry above it
          for (int j = 0; j <= i; j++) {
            pending[(pendingTop - j) & (MAX_PENDING - 1)] = null;
          }
          pendingTop = (pendingTop - i - 1) & (MAX_PENDING - 1);
          pendingSize -= i + 1;
          return context;
        }
      }
      return null;
    }

    boolean enter(@Nullable ClassLoader loader, String internalName) {
      for (int i = activeDepth - 1; i >= 0; i--) {
        if (activeLoaders[i] == loader && activeNames[i].equals(internalName)) {
          return false;
        }
      }
      if (activeDepth == activeLoaders.length) {
        activeLoaders = Arrays.copyOf(activeLoaders, activeDepth * 2);
        activeNames = Arrays.copyOf(activeNames, activeDepth * 2);
      }
      activeLoaders[activeDepth] = loader;
      activeNames[activeDepth] = internalName;
      activeDepth++;
      return true;
    }

    void exit() {
      activeDepth--;
      activeLoaders[activeDepth] = null;
      activeNames[activeDepth] = null;
    }

    // bounded ring of parents whose preload failed; only used to skip preloading them again, so a
    // stale entry just sends a define down the incomplete path
    private final int[] failedKeyIds = new int[MAX_FAILED];
    private final String[] failedNames = new String[MAX_FAILED];
    private int failedNext;
    private int failedSize;

    boolean preloadFailed(int keyId, String internalName) {
      for (int i = 0; i < failedSize; i++) {
        if (failedKeyIds[i] == keyId && internalName.equals(failedNames[i])) {
          return true;
        }
      }
      return false;
    }

    void markPreloadFailed(int keyId, String internalName) {
      failedKeyIds[failedNext] = keyId;
      failedNames[failedNext] = internalName;
      failedNext = (failedNext + 1) & (MAX_FAILED - 1);
      if (failedSize < MAX_FAILED) {
        failedSize++;
      }
    }

    void forgetPreloadFailure(int keyId, String internalName) {
      for (int i = 0; i < failedSize; i++) {
        if (failedKeyIds[i] == keyId && internalName.equals(failedNames[i])) {
          failedNames[i] = null; // never matches again; the slot is reused when the ring wraps
        }
      }
    }
  }
}
