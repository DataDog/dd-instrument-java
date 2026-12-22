/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static datadog.instrument.glue.ObjectStoreGlue.*;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ASM9;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.classinject.ClassPreloader;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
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

  private static final Object enableLock = new Object();
  private static boolean enabled;

  private FieldInjector() {}

  /**
   * Enables object-store dispatch with an empty field-injection index.
   *
   * @param inst the instrumentation instance
   * @see #enableFieldInjection(Instrumentation, Map, Predicate)
   */
  public static void enableFieldInjection(Instrumentation inst) {
    enableFieldInjection(inst, Collections.emptyMap(), name -> false);
  }

  /**
   * Enables indexed field injection. The first successful enable wins; later calls are ignored. Key
   * and value names use {@link Class#getName()} form. The caller's map and sets are not retained.
   * Only indexed pairs can receive fields; other stores use weak storage. Classes loaded before
   * enable cannot gain fields themselves. The caller must ensure injected classes can resolve the
   * selected accessor and dispatch types.
   *
   * @param inst instrumentation instance
   * @param stores key type names mapped to their value type names
   * @param ignoredTypes deterministic, thread-safe predicate over internal names; must not load
   *     classes
   */
  public static void enableFieldInjection(
      Instrumentation inst, Map<String, Set<String>> stores, Predicate<String> ignoredTypes) {
    synchronized (enableLock) {
      if (enabled) {
        return;
      }

      String dispatchClass;
      String keyClass;
      boolean bootDispatch;
      try {
        ClassInjector.enableClassInjection(inst);
        ClassInjector.injectBootClasses(objectStoreBytecode());
        Class.forName(DISPATCH_ID, false, null)
            .getMethod("initialize", Lookup.class)
            .invoke(null, MethodHandles.lookup().in(GlobalObjectStore.class));
        dispatchClass = DISPATCH_ID.replace('.', '/');
        keyClass = KEY_ID.replace('.', '/');
        bootDispatch = true;
      } catch (Throwable ignore) {
        dispatchClass = "datadog/instrument/fieldinject/ObjectStoreDispatch";
        keyClass = "datadog/instrument/fieldinject/KeyWithValue";
        bootDispatch = false;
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

      try {
        InjectableStores snapshot = InjectableStores.snapshot(stores);
        if (snapshot.storeCount() != 0) {
          boolean bootEligible =
              bootDispatch
                  || Class.forName(
                              keyClass.replace('/', '.'),
                              false,
                              FieldInjector.class.getClassLoader())
                          .getClassLoader()
                      == null;
          FieldInjectDecider decider =
              new FieldInjectDecider(snapshot, ignoredTypes, bootEligible, keyClass);
          FieldInjectPatch patch = new FieldInjectPatch(snapshot, dispatchClass, keyClass);
          FieldInjectTransformer.warmUp(decider, patch);
          inst.addTransformer(new FieldInjectTransformer(decider, patch), false);
          ClassPreloader.enableClassPreloading(inst, decider);
        }
      } catch (Throwable ignore) {
        // The redirect succeeded. Keep dispatch working through the weak store on failure.
      }
    }
  }

  private static Map<String, byte[]> objectStoreBytecode() {
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    addGlue(bytecode, KEY_ID, KEY);
    addGlue(bytecode, DETACHED_KEY_ID, DETACHED_KEY);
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
