/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.ASM9;
import static org.objectweb.asm.Opcodes.ILOAD;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.V1_8;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.glue.DefineHookGlue;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.security.ProtectionDomain;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/**
 * Patches {@code ClassLoader.defineClass} so a {@link ClassDefinitionListener} observes each class
 * before it is defined.
 */
public final class ClassPreloader {

  private static final String HOOK_CLASS = DefineHookGlue.HOOK_ID.replace('.', '/');

  private static final Class<?>[] NO_INTERFACES = {};

  private static final Object enableLock = new Object();
  private static boolean enabled;

  @Nullable private static volatile ClassDefinitionListener listener;

  private ClassPreloader() {}

  /**
   * Enables class preloading via {@link Instrumentation}. The first successful call wins; later
   * calls are ignored, whatever their listener. If enabling fails nothing is installed and a later
   * call may try again.
   *
   * @param inst the instrumentation instance
   * @param listener the listener to notify before each class definition
   */
  public static void enableClassPreloading(Instrumentation inst, ClassDefinitionListener listener) {
    if (listener == null) {
      throw new NullPointerException("listener");
    }
    synchronized (enableLock) {
      if (enabled) {
        return;
      }
      DefineClassTransformer transformer = new DefineClassTransformer();
      try {
        ClassInjector.enableClassInjection(inst);
        initializeHook();
        warmUp();
        // store the listener before the hook goes live, so there is never a hook without one
        ClassPreloader.listener = listener;
        inst.addTransformer(transformer, true);
        inst.retransformClasses(ClassLoader.class);
        enabled = true;
      } catch (Throwable ignore) {
        inst.removeTransformer(transformer);
        ClassPreloader.listener = null;
      }
    }
  }

  /** Injects the boot bridge (once per JVM) and binds it to this class; first binding wins. */
  private static void initializeHook() throws Exception {
    Class<?> hook;
    try {
      hook = Class.forName(DefineHookGlue.HOOK_ID, false, null);
    } catch (ClassNotFoundException e) {
      hook =
          ClassInjector.injectBootClass(
              DefineHookGlue.HOOK_ID, DefineHookGlue.HOOK.getBytes(ISO_8859_1));
    }
    hook.getMethod("initialize", Lookup.class).invoke(null, MethodHandles.lookup());
  }

  /** Runs the observer's code path once, so its classes are loaded before the hook goes live. */
  private static void warmUp() {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(
        V1_8, ACC_PUBLIC, "datadog/instrument/classinject/$Warmup", null, "java/lang/Object", null);
    cw.visitEnd();
    byte[] bytes = cw.toByteArray();
    observe(ClassPreloader.class.getClassLoader(), bytes, 0, bytes.length, (l, a, n, s, i) -> null);
  }

  /**
   * Called by the boot bridge before {@code ClassLoader.defineClass} defines a class.
   *
   * @param loader the defining class-loader
   * @param bytes the class-file buffer
   * @param offset where the class-file starts
   * @param length the class-file length
   */
  static void beforeDefine(@Nullable ClassLoader loader, byte[] bytes, int offset, int length) {
    ClassDefinitionListener current = listener;
    if (loader != null && current != null) {
      observe(loader, bytes, offset, length, current);
    }
  }

  private static void observe(
      ClassLoader loader, byte[] bytes, int offset, int length, ClassDefinitionListener current) {
    try {
      if (length < 10 || !hasMagic(bytes, offset)) {
        return;
      }
      ClassHeader header = ClassFile.header(bytes, offset);
      current.beforeDefine(loader, header.access, header.className, null, NO_INTERFACES);
    } catch (Throwable ignore) {
      // never block or fail a class definition
    }
  }

  private static boolean hasMagic(byte[] bytes, int offset) {
    return (bytes[offset] & 0xFF) == 0xCA
        && (bytes[offset + 1] & 0xFF) == 0xFE
        && (bytes[offset + 2] & 0xFF) == 0xBA
        && (bytes[offset + 3] & 0xFF) == 0xBE;
  }

  /** Applies {@link DefineClassPatch} whenever {@code ClassLoader} is retransformed. */
  static final class DefineClassTransformer implements ClassFileTransformer {
    private static final String CLASS_LOADER = "java/lang/ClassLoader";

    @Override
    @Nullable
    public byte[] transform(
        @Nullable ClassLoader loader,
        @Nullable String className,
        @Nullable Class<?> classBeingRedefined,
        @Nullable ProtectionDomain protectionDomain,
        byte[] bytecode) {
      if (classBeingRedefined == null || !CLASS_LOADER.equals(className)) {
        return null;
      }
      ClassReader cr = new ClassReader(bytecode);
      ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
      cr.accept(new DefineClassPatch(cw), 0);
      return cw.toByteArray();
    }
  }

  /** Calls the boot bridge on entry to both public {@code defineClass} overloads. */
  static final class DefineClassPatch extends ClassVisitor {
    private static final String BYTES_DEFINE =
        "(Ljava/lang/String;[BIILjava/security/ProtectionDomain;)Ljava/lang/Class;";
    private static final String BUFFER_DEFINE =
        "(Ljava/lang/String;Ljava/nio/ByteBuffer;Ljava/security/ProtectionDomain;)Ljava/lang/Class;";

    DefineClassPatch(ClassVisitor cv) {
      super(ASM9, cv);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (!"defineClass".equals(name)) {
        return mv;
      }
      if (BYTES_DEFINE.equals(descriptor)) {
        return new MethodVisitor(ASM9, mv) {
          @Override
          public void visitCode() {
            super.visitCode();
            // beforeDefine(this, bytes, offset, length)
            super.visitVarInsn(ALOAD, 0);
            super.visitVarInsn(ALOAD, 2);
            super.visitVarInsn(ILOAD, 3);
            super.visitVarInsn(ILOAD, 4);
            super.visitMethodInsn(
                INVOKESTATIC, HOOK_CLASS, "beforeDefine", "(Ljava/lang/ClassLoader;[BII)V", false);
          }
        };
      }
      if (BUFFER_DEFINE.equals(descriptor)) {
        return new MethodVisitor(ASM9, mv) {
          @Override
          public void visitCode() {
            super.visitCode();
            // beforeDefine(this, buffer)
            super.visitVarInsn(ALOAD, 0);
            super.visitVarInsn(ALOAD, 2);
            super.visitMethodInsn(
                INVOKESTATIC,
                HOOK_CLASS,
                "beforeDefine",
                "(Ljava/lang/ClassLoader;Ljava/nio/ByteBuffer;)V",
                false);
          }
        };
      }
      return mv;
    }
  }
}
