/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static datadog.instrument.glue.ObjectStoreGlue.*;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ACC_SUPER;
import static org.objectweb.asm.Opcodes.ASM9;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.V1_8;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.classinject.ClassPreloader;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Enables field injection for {@link ObjectStore}. */
public final class FieldInjector {

  private static final String LOCAL_DISPATCH_CLASS =
      "datadog/instrument/fieldinject/ObjectStoreDispatch";
  private static final String LOCAL_KEY_CLASS = "datadog/instrument/fieldinject/KeyWithValue";

  private static final Object enableLock = new Object();
  private static boolean enabled;

  private FieldInjector() {}

  /**
   * Enables field injection via {@link Instrumentation}, with no injectable stores.
   *
   * @param inst the instrumentation instance
   */
  public static void enableFieldInjection(Instrumentation inst) {
    enableFieldInjection(inst, Collections.emptyMap(), name -> false);
  }

  /**
   * Enables field injection via {@link Instrumentation}. Only the first successful call has any
   * effect; later calls return immediately, whatever their stores or predicate.
   *
   * <p>The caller must make sure the selected {@code KeyWithValue} and dispatch types are visible
   * to injected classes.
   *
   * @param inst the instrumentation instance
   * @param stores key type name to value type names, in {@link Class#getName()} form
   * @param ignoredTypes tested with internal names of classes that must never be injected; must be
   *     deterministic, thread-safe and must not load classes
   */
  public static void enableFieldInjection(
      Instrumentation inst, Map<String, Set<String>> stores, Predicate<String> ignoredTypes) {
    synchronized (enableLock) {
      if (enabled) {
        return;
      }

      String dispatchClass;
      String keyClass;
      boolean bootEligible;
      try {
        ClassInjector.enableClassInjection(inst);
        ClassInjector.injectBootClasses(objectStoreBytecode());
        Class.forName(DISPATCH_ID, false, null)
            .getMethod("initialize", Lookup.class)
            .invoke(null, MethodHandles.lookup().in(GlobalObjectStore.class));
        dispatchClass = DISPATCH_ID.replace('.', '/');
        keyClass = KEY_ID.replace('.', '/');
        bootEligible = true;
      } catch (Throwable ignore) {
        dispatchClass = LOCAL_DISPATCH_CLASS;
        keyClass = LOCAL_KEY_CLASS;
        // the local KeyWithValue is in this package, so shares this class's loader
        bootEligible = FieldInjector.class.getClassLoader() == null;
      }

      // redirect object-store requests to the available dispatcher
      DispatchTransformer transformer = new DispatchTransformer(dispatchClass);
      try {
        inst.addTransformer(transformer, true);
        inst.retransformClasses(ObjectStore.class);
        enabled = true;
      } catch (Throwable ignore) {
        inst.removeTransformer(transformer);
        return;
      }

      // without the redirect no ObjectStore call reaches an accessor, so inject only after it
      try {
        enableStoreFields(inst, stores, ignoredTypes, dispatchClass, keyClass, bootEligible);
      } catch (Throwable ignore) {
        // field injection stays off; dispatch still works with the weak store
      }
    }
  }

  private static void enableStoreFields(
      Instrumentation inst,
      Map<String, Set<String>> storeMap,
      Predicate<String> ignoredTypes,
      String dispatchClass,
      String keyClass,
      boolean bootEligible) {
    InjectableStores stores = InjectableStores.snapshot(storeMap);
    if (stores.storeCount() == 0) {
      return;
    }
    FieldInjectDecider decider =
        new FieldInjectDecider(stores, ignoredTypes, bootEligible, keyClass);
    FieldInjectPatch patch = new FieldInjectPatch(stores, dispatchClass, keyClass);
    warmUp(decider, patch, storeMap);

    // register the transformer first: classes defined before preloading starts take the
    // incomplete path, as does every class if preloading fails to enable
    inst.addTransformer(new FieldInjectTransformer(decider, patch), false);
    try {
      ClassPreloader.enableClassPreloading(inst, decider);
    } catch (Throwable ignore) {
      // the incomplete path keeps decisions correct
    }
  }

  /**
   * Runs both decision paths and the patch on a synthetic class, so their classes are loaded before
   * the transformer is registered: anything our transformer loads mid-transform is never
   * transformed.
   */
  private static void warmUp(
      FieldInjectDecider decider, FieldInjectPatch patch, Map<String, Set<String>> storeMap) {
    try {
      String keyType = null;
      for (Map.Entry<String, Set<String>> entry : storeMap.entrySet()) {
        if (!entry.getValue().isEmpty()) {
          keyType = entry.getKey().replace('.', '/');
          break;
        }
      }
      if (keyType == null) {
        return;
      }
      ClassLoader loader = ClassLoader.getSystemClassLoader();
      ClassWriter cw = new ClassWriter(0);
      cw.visit(V1_8, ACC_PUBLIC | ACC_SUPER, keyType, null, "java/lang/Object", null);
      cw.visitEnd();
      byte[] bytecode = cw.toByteArray();

      InjectDecision decision =
          decider.decision(loader, ACC_PUBLIC, keyType, Object.class, new Class<?>[0]);
      if (decision != null) {
        patch.inject(bytecode, "java/lang/Object", new String[0], decision);
        // also warm the serialVersionUID path, including its digest
        patch.inject(
            bytecode,
            "java/lang/Object",
            new String[0],
            new InjectDecision(decision.declared, false, decision.detached, true));
      }
      MessageDigest.getInstance("SHA-1");
      ClassHeader header = ClassFile.header(bytecode);
      decision = decider.decideIncomplete(loader, header);
      if (decision != null) {
        patch.inject(bytecode, header.superName, header.interfaces, decision);
      }
    } catch (Throwable ignore) {
      // best effort
    }
  }

  private static Map<String, byte[]> objectStoreBytecode() {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    addGlue(bytecode, KEY_ID, KEY);
    addGlue(bytecode, KEY_DETACHED_ID, KEY_DETACHED);
    addGlue(bytecode, DISPATCH_ID, DISPATCH);
    return bytecode;
  }

  private static void addGlue(Map<String, byte[]> bytecode, String name, String glue) {
    bytecode.put(name, glue.getBytes(ISO_8859_1));
  }

  static final class DispatchTransformer implements ClassFileTransformer {
    private static final String OBJECT_STORE = "datadog/instrument/fieldinject/ObjectStore";

    private final String dispatchClass;

    DispatchTransformer(String dispatchClass) {
      this.dispatchClass = dispatchClass;
    }

    @Override
    @Nullable
    public byte[] transform(
        @Nullable ClassLoader loader,
        @Nullable String className,
        @Nullable Class<?> classBeingRedefined,
        @Nullable ProtectionDomain protectionDomain,
        byte[] bytecode) {
      if (classBeingRedefined == null || !OBJECT_STORE.equals(className)) {
        return null;
      }
      ClassReader cr = new ClassReader(bytecode);
      ClassWriter cw = new ClassWriter(cr, 0);
      cr.accept(new DispatchPatch(cw, dispatchClass), 0);
      return cw.toByteArray();
    }
  }

  static final class DispatchPatch extends ClassVisitor {
    private static final String GLOBAL_OBJECT_STORE =
        "datadog/instrument/fieldinject/GlobalObjectStore";

    private final String dispatchClass;

    DispatchPatch(ClassVisitor cv, String dispatchClass) {
      super(ASM9, cv);
      this.dispatchClass = dispatchClass;
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
      // Static cleanup stays with the global store; only instance accessors use dispatch.
      if ((access & ACC_STATIC) != 0) {
        return mv;
      }
      return new MethodVisitor(ASM9, mv) {
        @Override
        public void visitMethodInsn(
            int opcode, String owner, String name, String descriptor, boolean isInterface) {
          if (opcode == INVOKESTATIC && GLOBAL_OBJECT_STORE.equals(owner)) {
            owner = dispatchClass;
          }
          super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }
      };
    }
  }
}
