/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.classinject;

import static datadog.instrument.glue.DefineHookGlue.HOOK;
import static datadog.instrument.glue.DefineHookGlue.HOOK_ID;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.utils.ClassLoaderIndex;
import datadog.instrument.utils.JVM;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.security.ProtectionDomain;
import java.util.Objects;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Loads class hierarchies before {@link ClassLoader}'s class-definition methods run. */
public final class ClassPreloader {
  private static final Object enableLock = new Object();
  private static final Class<?>[] NO_INTERFACES = new Class<?>[0];
  private static volatile ClassDefinitionListener listener;
  private static boolean enabled;

  private ClassPreloader() {}

  /**
   * Enables class-definition observation. The first successful call's listener wins. Installation
   * failures are contained and a later call may retry.
   *
   * @param inst instrumentation used to patch {@code ClassLoader}
   * @param observer consumer of definition observations
   */
  public static void enableClassPreloading(Instrumentation inst, ClassDefinitionListener observer) {
    synchronized (enableLock) {
      if (enabled) {
        return;
      }
      Objects.requireNonNull(observer, "observer");
      DefineClassTransformer transformer = new DefineClassTransformer();
      try {
        ClassInjector.enableClassInjection(inst);
        Class<?> hook = ClassInjector.injectBootClass(HOOK_ID, HOOK.getBytes(ISO_8859_1));

        // Resolve the observer and ASM paths before entering a transformer or enabling the hook.
        byte[] warmup;
        try (InputStream input =
            ClassLoader.class.getResourceAsStream("/java/lang/ClassLoader.class")) {
          warmup = JVM.readAllBytes(Objects.requireNonNull(input));
        }
        transformer.transform(null, "java/lang/ClassLoader", ClassLoader.class, null, warmup);
        listener = observer;
        beforeDefine(ClassPreloader.class.getClassLoader(), warmup, 0, warmup.length);
        hook.getMethod("initialize", MethodHandles.Lookup.class)
            .invoke(null, MethodHandles.lookup());
        hook.getMethod("beforeDefine", ClassLoader.class, byte[].class, int.class, int.class)
            .invoke(null, null, new byte[0], 0, 0);
        hook.getMethod("beforeDefine", ClassLoader.class, ByteBuffer.class)
            .invoke(null, null, ByteBuffer.allocateDirect(0));

        inst.addTransformer(transformer, true);
        inst.retransformClasses(ClassLoader.class);
        enabled = true;
      } catch (Throwable ignore) {
        listener = null;
        try {
          inst.removeTransformer(transformer);
        } catch (Throwable ignored) {
          // Instrumentation can be unavailable even for cleanup.
        }
      }
    }
  }

  static void beforeDefine(@Nullable ClassLoader loader, byte[] bytes, int offset, int length) {
    try {
      if (loader == null
          || length < 4
          || offset < 0
          || offset > bytes.length - length
          || bytes[offset] != (byte) 0xCA
          || bytes[offset + 1] != (byte) 0xFE
          || bytes[offset + 2] != (byte) 0xBA
          || bytes[offset + 3] != (byte) 0xBE) {
        return;
      }
      ClassHeader header = ClassFile.header(bytes, offset);
      ClassDefinitionContext.State state = ClassDefinitionContext.state();
      boolean entered = state.enter(loader, header.className);
      Object payload = null;
      boolean complete = false;
      try {
        if (entered
            && !"java/lang/Object".equals(header.className)
            && !header.className.equals(header.superName)) {
          Class<?> parent =
              header.superName == null
                  ? null
                  : "java/lang/Object".equals(header.superName)
                      ? Object.class
                      : loader.loadClass(header.superName.replace('/', '.'));
          Class<?>[] interfaces =
              header.interfaces.length == 0
                  ? NO_INTERFACES
                  : new Class<?>[header.interfaces.length];
          for (int i = 0; i < interfaces.length; i++) {
            interfaces[i] = loader.loadClass(header.interfaces[i].replace('/', '.'));
          }
          ClassDefinitionListener observer = listener;
          if (observer != null) {
            payload =
                observer.beforeDefine(loader, header.access, header.className, parent, interfaces);
            complete = true;
          }
        }
      } catch (Throwable ignore) {
        // Publish an incomplete entry so a stale successful attempt cannot be consumed instead.
      } finally {
        if (entered) {
          state.exit();
        }
        state.push(
            new ClassDefinitionContext(
                ClassLoaderIndex.getClassLoaderKeyId(loader),
                header.className,
                header.superName,
                header.interfaces,
                payload,
                complete));
      }
    } catch (Throwable ignore) {
      // A definition hook must never change the error reported by the JVM.
    }
  }

  private static final class DefineClassTransformer implements ClassFileTransformer {
    @Override
    @Nullable
    public byte[] transform(
        @Nullable ClassLoader loader,
        @Nullable String name,
        @Nullable Class<?> redefined,
        @Nullable ProtectionDomain domain,
        byte[] bytes) {
      if (redefined != ClassLoader.class || !"java/lang/ClassLoader".equals(name)) {
        return null;
      }
      ClassReader reader = new ClassReader(bytes);
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      reader.accept(new DefineClassPatch(writer), 0);
      return writer.toByteArray();
    }
  }

  static final class DefineClassPatch extends ClassVisitor {
    private static final String ARRAY_DEFINE =
        "(Ljava/lang/String;[BIILjava/security/ProtectionDomain;)Ljava/lang/Class;";
    private static final String BUFFER_DEFINE =
        "(Ljava/lang/String;Ljava/nio/ByteBuffer;Ljava/security/ProtectionDomain;)Ljava/lang/Class;";

    DefineClassPatch(ClassVisitor visitor) {
      super(ASM9, visitor);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
      if (!"defineClass".equals(name)
          || (!ARRAY_DEFINE.equals(descriptor) && !BUFFER_DEFINE.equals(descriptor))) {
        return mv;
      }
      final boolean array = ARRAY_DEFINE.equals(descriptor);
      return new MethodVisitor(ASM9, mv) {
        @Override
        public void visitCode() {
          super.visitCode();
          mv.visitVarInsn(ALOAD, 0);
          mv.visitVarInsn(ALOAD, 2);
          if (array) {
            mv.visitVarInsn(ILOAD, 3);
            mv.visitVarInsn(ILOAD, 4);
          }
          mv.visitMethodInsn(
              INVOKESTATIC,
              HOOK_ID.replace('.', '/'),
              "beforeDefine",
              array
                  ? "(Ljava/lang/ClassLoader;[BII)V"
                  : "(Ljava/lang/ClassLoader;Ljava/nio/ByteBuffer;)V",
              false);
        }
      };
    }
  }
}
