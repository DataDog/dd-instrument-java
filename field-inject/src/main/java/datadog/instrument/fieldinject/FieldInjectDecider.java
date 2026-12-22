/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.ACC_INTERFACE;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classinject.ClassDefinitionListener;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.utils.ClassInfoCache;
import datadog.instrument.utils.ClassLoaderIndex;
import datadog.instrument.utils.ClassNameTrie;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.function.Predicate;
import javax.annotation.Nullable;

/**
 * Decides which stores get injected fields, memoising the {@link InjectionState} of each class.
 *
 * <p>Only {@link Class#getName()}, {@link Class#getSuperclass()} and {@link Class#getInterfaces()}
 * are used on classes: no member reflection and no class loading.
 *
 * <p>Eligibility is deterministic and fixed at construction, and is the same everywhere: interfaces
 * are never injected, nor are classes whose internal name matches the ignore predicate, nor boot
 * classes unless {@code bootEligible}. Because of this a class that got a marker would get the same
 * decision again, so its coverage can be replayed from the marker alone.
 */
final class FieldInjectDecider implements ClassDefinitionListener {

  private static final long[] NO_BITS = {};

  private static final int PARENT_CACHE_CAPACITY = 4096;

  private final InjectableStores stores;
  private final ClassNameTrie keyTypes;
  private final int serializableOrdinal;
  private final int words;

  private final Predicate<String> ignoredTypes;
  private final boolean bootEligible;

  /** Internal name of the selected {@code KeyWithValue} marker. */
  final String keyClass;

  /** Internal name of the selected {@code KeyWithValue$Detached} marker. */
  final String detachedClass;

  /** Dotted name of the selected {@code KeyWithValue} marker. */
  final String keyClassName;

  /** Dotted name of the selected {@code KeyWithValue$Detached} marker. */
  final String detachedClassName;

  private final ClassValue<InjectionState> states =
      new ClassValue<InjectionState>() {
        @Override
        protected InjectionState computeValue(Class<?> type) {
          return compute(type);
        }
      };

  /** Resolved summaries of parents read from class-files, scoped by class-loader key id. */
  private final ClassInfoCache<ParentSummary> parentSummaries =
      new ClassInfoCache<>(PARENT_CACHE_CAPACITY);

  /**
   * @param stores the injectable stores
   * @param ignoredTypes internal names of classes that must not be injected
   * @param bootEligible whether boot classes may be injected
   * @param keyClass internal name of the selected {@code KeyWithValue} marker
   */
  FieldInjectDecider(
      InjectableStores stores,
      Predicate<String> ignoredTypes,
      boolean bootEligible,
      String keyClass) {
    this.stores = stores;
    this.keyTypes = stores.keyTypes();
    this.serializableOrdinal = stores.serializableOrdinal();
    this.words = (stores.applicabilityBitCount() + 63) >>> 6;
    this.ignoredTypes = ignoredTypes;
    this.bootEligible = bootEligible;
    this.keyClass = keyClass;
    this.detachedClass = keyClass + "$Detached";
    this.keyClassName = keyClass.replace('/', '.');
    this.detachedClassName = detachedClass.replace('/', '.');
  }

  /**
   * Returns the memoised state of a loaded class.
   *
   * @param type the class
   * @return its injection state
   */
  InjectionState of(Class<?> type) {
    return states.get(type);
  }

  /**
   * Returns the stores with a field at or above the loaded class.
   *
   * @param type the class
   * @return store-ordinal bits (never mutate)
   */
  long[] coverage(Class<?> type) {
    return of(type).coverage;
  }

  /**
   * Returns the applicable key types of a class that is not yet defined. The result is not cached.
   *
   * @param internalName the class's internal name
   * @param superClass the superclass; {@code null} if none
   * @param interfaces the directly implemented interfaces
   * @return key-type ordinal bits (never mutate: it may be a parent's array)
   */
  long[] applicable(String internalName, @Nullable Class<?> superClass, Class<?>[] interfaces) {
    long[] applicable =
        superClass != null ? of(superClass).applicable : InjectionState.EMPTY.applicable;
    for (Class<?> iface : interfaces) {
      applicable = union(applicable, of(iface).applicable);
    }
    return withOrdinal(applicable, keyTypes.apply(internalName));
  }

  /** Called in the define hook once every parent has been preloaded. */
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

  /**
   * Decides the stores to declare in a class whose parents are all loaded.
   *
   * @return store-ordinal bits to declare; empty if the class is not eligible
   */
  long[] decide(
      @Nullable ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces) {
    long[] applicable = applicable(className, superClass, interfaces);
    return declared(loader, access, className, applicable, superCoverage(superClass));
  }

  /**
   * Decides field injection for a class whose parents are all loaded.
   *
   * @return the decision; {@code null} if there is nothing to inject
   */
  @Nullable
  InjectDecision decision(
      @Nullable ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces) {
    long[] applicable = applicable(className, superClass, interfaces);
    long[] inherited = superCoverage(superClass);
    long[] declared = declared(loader, access, className, applicable, inherited);
    if (isEmpty(declared)) {
      return null;
    }
    return new InjectDecision(
        declared, !isEmpty(inherited), false, has(applicable, serializableOrdinal));
  }

  /**
   * Decides field injection without loaded parents, reading their class-files instead. Inherited
   * coverage is never predicted: the decision declares every applicable store and is detached.
   *
   * @param loader the defining class-loader
   * @param header the header of the class being defined
   * @return the detached decision; {@code null} if there is nothing to inject
   */
  @Nullable
  InjectDecision decideIncomplete(@Nullable ClassLoader loader, ClassHeader header) {
    if (!eligible(loader, header.access)) {
      return null;
    }
    ParentSummary parents = parents(loader, ClassLoaderIndex.getClassLoaderKeyId(loader), header);
    long[] applicable = withOrdinal(parents.applicable, keyTypes.apply(header.className));
    long[] declared = stores.storesForKeys(applicable);
    if (isEmpty(declared) || ignoredTypes.test(header.className)) {
      return null;
    }
    return new InjectDecision(
        declared, false, true, parents.unknown || has(applicable, serializableOrdinal));
  }

  /**
   * Reads a class-file for the incomplete path: boot classes are looked up as system resources,
   * which also covers agent jars appended to the boot class path.
   *
   * @return the class-file; {@code null} if it couldn't be read
   */
  @Nullable
  byte[] readClassFile(@Nullable ClassLoader loader, String internalName) {
    String resource = internalName + ".class";
    try (InputStream in =
        loader != null
            ? loader.getResourceAsStream(resource)
            : ClassLoader.getSystemResourceAsStream(resource)) {
      if (in == null) {
        return null;
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      for (int n; (n = in.read(buf)) >= 0; ) {
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    } catch (Throwable e) {
      return null;
    }
  }

  private boolean eligible(@Nullable ClassLoader loader, int access) {
    return (access & ACC_INTERFACE) == 0 && (loader != null || bootEligible);
  }

  private long[] superCoverage(@Nullable Class<?> superClass) {
    return superClass != null ? coverage(superClass) : InjectionState.EMPTY.coverage;
  }

  /** Eligible stores of the applicable key types, minus those inherited from the superclass. */
  private long[] declared(
      @Nullable ClassLoader loader,
      int access,
      String className,
      long[] applicable,
      long[] inherited) {
    if (!eligible(loader, access)) {
      return NO_BITS;
    }
    long[] declared = stores.storesForKeys(applicable);
    for (int i = 0, n = Math.min(declared.length, inherited.length); i < n; i++) {
      declared[i] &= ~inherited[i];
    }
    // only consult the ignore predicate when there is something to declare
    if (isEmpty(declared) || ignoredTypes.test(className)) {
      return NO_BITS;
    }
    return declared;
  }

  private InjectionState compute(Class<?> type) {
    Class<?> superClass = type.getSuperclass();
    InjectionState superState = superClass != null ? of(superClass) : InjectionState.EMPTY;
    long[] applicable = superState.applicable;
    boolean marked = false;
    for (Class<?> iface : type.getInterfaces()) {
      String name = iface.getName();
      if (name.equals(keyClassName) || name.equals(detachedClassName)) {
        marked = true;
      }
      applicable = union(applicable, of(iface).applicable);
    }
    applicable = withOrdinal(applicable, keyTypes.apply(type.getName()));

    // replay: a marked class has a field for every store it is applicable to
    long[] coverage = superState.coverage;
    if (marked) {
      long[] replayed = stores.storesForKeys(applicable);
      if (!sameBits(replayed, coverage)) {
        coverage = isEmpty(replayed) ? InjectionState.EMPTY.coverage : replayed;
      }
    }

    if (applicable == superState.applicable && coverage == superState.coverage) {
      return superState;
    }
    return new InjectionState(applicable, coverage);
  }

  /** Combines the summaries of a class-file's parents, read as class-files. */
  private ParentSummary parents(@Nullable ClassLoader loader, int loaderKeyId, ClassHeader header) {
    long[] applicable = NO_BITS;
    boolean unknown = false;
    if (header.superName != null) {
      ParentSummary parent = summary(loader, loaderKeyId, header.superName);
      applicable = union(applicable, parent.applicable);
      unknown = parent.unknown;
    }
    for (String iface : header.interfaces) {
      ParentSummary parent = summary(loader, loaderKeyId, iface);
      applicable = union(applicable, parent.applicable);
      unknown |= parent.unknown;
    }
    return ParentSummary.of(applicable, unknown);
  }

  /** Resolves a parent's summary from its class-file, memoised per class-loader. */
  private ParentSummary summary(@Nullable ClassLoader loader, int loaderKeyId, String name) {
    ParentSummary summary = parentSummaries.find(name, loaderKeyId);
    if (summary != null) {
      return summary;
    }
    // a name already in progress on this thread is part of a cycle: treat it as unreadable
    if (ClassDefinitionContext.enter(loader, name)) {
      try {
        summary = read(loader, loaderKeyId, name);
      } finally {
        ClassDefinitionContext.exit();
      }
    } else {
      summary = ParentSummary.UNKNOWN;
    }
    parentSummaries.share(name, summary, loaderKeyId);
    return summary;
  }

  private ParentSummary read(@Nullable ClassLoader loader, int loaderKeyId, String name) {
    byte[] bytecode = readClassFile(loader, name);
    if (bytecode == null) {
      return ParentSummary.UNKNOWN;
    }
    ClassHeader header;
    try {
      header = ClassFile.header(bytecode);
    } catch (Throwable e) {
      return ParentSummary.UNKNOWN;
    }
    ParentSummary parents = parents(loader, loaderKeyId, header);
    return ParentSummary.of(withOrdinal(parents.applicable, keyTypes.apply(name)), parents.unknown);
  }

  /** Returns {@code bits} with the ordinal set, copying only when the bit is not already set. */
  private long[] withOrdinal(long[] bits, int ordinal) {
    if (ordinal < 0 || has(bits, ordinal)) {
      return bits;
    }
    long[] result = bits.length == 0 ? new long[words] : bits.clone();
    result[ordinal >>> 6] |= 1L << ordinal;
    return result;
  }

  /** Returns the union, reusing either array when it already contains the other. */
  private static long[] union(long[] acc, long[] add) {
    if (add.length == 0 || add == acc) {
      return acc;
    }
    if (acc.length == 0) {
      return add;
    }
    long[] result = acc;
    for (int i = 0; i < add.length; i++) {
      if ((add[i] & ~acc[i]) != 0) {
        if (result == acc) {
          result = acc.clone();
        }
        result[i] |= add[i];
      }
    }
    return result;
  }

  /** Compares bitsets, treating missing words as zero. */
  private static boolean sameBits(long[] a, long[] b) {
    for (int i = 0, n = Math.max(a.length, b.length); i < n; i++) {
      if ((i < a.length ? a[i] : 0) != (i < b.length ? b[i] : 0)) {
        return false;
      }
    }
    return true;
  }

  /**
   * @param bits the bitset
   * @param ordinal the bit
   * @return {@code true} if the bit is set
   */
  static boolean has(long[] bits, int ordinal) {
    int word = ordinal >>> 6;
    return word < bits.length && (bits[word] & (1L << ordinal)) != 0;
  }

  /**
   * @param bits the bitset
   * @return {@code true} if no bit is set
   */
  static boolean isEmpty(long[] bits) {
    for (long word : bits) {
      if (word != 0) {
        return false;
      }
    }
    return true;
  }

  /** Applicability of a parent read as a class-file; unknown means serializability is unknown. */
  private static final class ParentSummary {
    static final ParentSummary NOTHING = new ParentSummary(NO_BITS, false);
    static final ParentSummary UNKNOWN = new ParentSummary(NO_BITS, true);

    final long[] applicable;
    final boolean unknown;

    private ParentSummary(long[] applicable, boolean unknown) {
      this.applicable = applicable;
      this.unknown = unknown;
    }

    static ParentSummary of(long[] applicable, boolean unknown) {
      if (applicable.length == 0) {
        return unknown ? UNKNOWN : NOTHING;
      }
      return new ParentSummary(applicable, unknown);
    }
  }
}
