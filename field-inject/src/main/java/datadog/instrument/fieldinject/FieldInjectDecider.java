/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.ACC_INTERFACE;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classinject.ClassDefinitionListener;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.utils.ClassInfoCache;
import datadog.instrument.utils.ClassLoaderIndex;
import datadog.instrument.utils.JVM;
import java.io.InputStream;
import java.util.Arrays;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/** Computes store applicability and caches compact summaries on loaded classes. */
final class FieldInjectDecider implements ClassDefinitionListener {
  private final InjectableStores stores;
  final Predicate<String> ignoredTypes;
  final boolean bootEligible;
  final String keyClass;
  final String detachedKeyClass;
  final String keyName;
  final String detachedKeyName;
  private final ClassInfoCache<ResolvedType> resources = new ClassInfoCache<>(4096);

  private final ClassValue<InjectionState> states =
      new ClassValue<InjectionState>() {
        @Override
        protected InjectionState computeValue(Class<?> type) {
          Class<?> parent = type.getSuperclass();
          InjectionState inherited = parent == null ? InjectionState.EMPTY : of(parent);
          Class<?>[] interfaces = type.getInterfaces();
          long[] applicable = applicable(type.getName(), parent, interfaces);
          if (isEmpty(applicable)) {
            return InjectionState.EMPTY;
          }
          long[] coverage = inherited.coverage;
          for (Class<?> iface : interfaces) {
            String name = iface.getName();
            if (keyName.equals(name) || detachedKeyName.equals(name)) {
              coverage = stores.storesForKeys(applicable);
              if (Arrays.equals(coverage, inherited.coverage)) {
                coverage = inherited.coverage;
              }
              break;
            }
          }
          if (applicable == inherited.applicable && coverage == inherited.coverage) {
            return inherited;
          }
          return new InjectionState(applicable, coverage);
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

  long[] coverage(@Nullable Class<?> type) {
    return type == null ? InjectionState.NO_BITS : of(type).coverage;
  }

  @Override
  @Nullable
  public Object beforeDefine(
      ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces) {
    return decision(loader, access, className, superClass, interfaces);
  }

  long[] decide(
      @Nullable ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces) {
    return declared(
        applicable(className, superClass, interfaces),
        loader,
        access,
        className,
        coverage(superClass));
  }

  @Nullable
  InjectDecision decision(
      @Nullable ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces) {
    long[] applicable = applicable(className, superClass, interfaces);
    long[] inherited = coverage(superClass);
    long[] declared = declared(applicable, loader, access, className, inherited);
    return isEmpty(declared)
        ? null
        : new InjectDecision(
            declared, !isEmpty(inherited), false, has(applicable, stores.serializableOrdinal()));
  }

  private long[] declared(
      long[] applicable, @Nullable ClassLoader loader, int access, String name, long[] inherited) {
    if ((access & ACC_INTERFACE) != 0 || (loader == null && !bootEligible)) {
      return InjectionState.NO_BITS;
    }
    long[] declared = stores.storesForKeys(applicable);
    if (isEmpty(declared) || ignoredTypes.test(name)) {
      return InjectionState.NO_BITS;
    }
    for (int i = 0; i < inherited.length; i++) {
      declared[i] &= ~inherited[i];
    }
    return isEmpty(declared) ? InjectionState.NO_BITS : declared;
  }

  @Nullable
  InjectDecision decideIncomplete(@Nullable ClassLoader loader, ClassHeader header) {
    int keyId = ClassLoaderIndex.getClassLoaderKeyId(loader);
    ResolvedType parents = resolveParents(loader, header, keyId);
    long[] applicable = addName(parents.applicable, header.className);
    long[] declared =
        declared(applicable, loader, header.access, header.className, InjectionState.NO_BITS);
    return isEmpty(declared)
        ? null
        : new InjectDecision(
            declared,
            false,
            true,
            parents.serializable || has(applicable, stores.serializableOrdinal()));
  }

  private ResolvedType resolveParents(@Nullable ClassLoader loader, ClassHeader header, int keyId) {
    long[] applicable = InjectionState.NO_BITS;
    boolean serializable = false;
    if (header.superName != null) {
      ResolvedType parent = resolve(loader, header.superName, keyId);
      applicable = parent.applicable;
      serializable = parent.serializable;
    }
    for (String name : header.interfaces) {
      ResolvedType iface = resolve(loader, name, keyId);
      applicable = union(applicable, iface.applicable);
      serializable |= iface.serializable;
    }
    return new ResolvedType(applicable, serializable);
  }

  private ResolvedType resolve(@Nullable ClassLoader loader, String name, int keyId) {
    ResolvedType cached = resources.find(name, keyId);
    if (cached != null) {
      return cached;
    }
    ResolvedType resolved = ResolvedType.UNKNOWN;
    boolean entered = ClassDefinitionContext.enter(loader, name);
    try {
      if (entered) {
        byte[] bytes = readClassFile(loader, name);
        if (bytes != null) {
          ClassHeader header = ClassFile.header(bytes);
          ResolvedType parents = resolveParents(loader, header, keyId);
          long[] applicable = addName(parents.applicable, header.className);
          resolved =
              new ResolvedType(
                  applicable,
                  parents.serializable || has(applicable, stores.serializableOrdinal()));
        }
      }
    } catch (Throwable ignore) {
      // An unreadable parent contributes no key bits, but its serializability is unknown.
    } finally {
      if (entered) {
        ClassDefinitionContext.exit();
      }
    }
    resources.share(name, resolved, keyId);
    return resolved;
  }

  @Nullable
  byte[] readClassFile(@Nullable ClassLoader loader, String internalName) {
    String resource = internalName + ".class";
    try (InputStream input =
        loader == null
            ? ClassLoader.getSystemResourceAsStream(resource)
            : loader.getResourceAsStream(resource)) {
      return input == null ? null : JVM.readAllBytes(input);
    } catch (Throwable ignore) {
      return null;
    }
  }

  long[] applicable(String internalName, @Nullable Class<?> superClass, Class<?>[] interfaces) {
    long[] result = superClass == null ? InjectionState.NO_BITS : of(superClass).applicable;
    for (Class<?> iface : interfaces) {
      result = union(result, of(iface).applicable);
    }
    return addName(result, internalName);
  }

  private long[] addName(long[] result, String internalName) {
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

  /** Only resolved facts are cached, never headers, bytecode, classes or loaders. */
  private static final class ResolvedType {
    static final ResolvedType UNKNOWN = new ResolvedType(InjectionState.NO_BITS, true);
    final long[] applicable;
    final boolean serializable;

    ResolvedType(long[] applicable, boolean serializable) {
      this.applicable = applicable;
      this.serializable = serializable;
    }
  }
}
