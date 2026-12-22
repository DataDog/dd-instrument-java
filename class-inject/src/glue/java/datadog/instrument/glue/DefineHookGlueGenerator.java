/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.glue;

import static datadog.instrument.glue.GlueGenerator.classHeader;
import static datadog.instrument.glue.GlueGenerator.packBytecode;
import static org.objectweb.asm.ClassWriter.COMPUTE_FRAMES;
import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

/**
 * Generates the boot-visible bridge that {@code ClassLoader.defineClass} calls before a class is
 * defined. The bridge forwards each call through {@code invokedynamic} to a static {@code
 * beforeDefine(ClassLoader,byte[],int,int)} method on the class of the lookup passed to its {@code
 * initialize} method; the first initialization wins.
 *
 * <p>Both {@code beforeDefine} methods wrap their entire body in a catch-all handler that just
 * returns, so nothing they do can escape from {@code defineClass}.
 */
final class DefineHookGlueGenerator {
  // our bridge must be located inside the java.lang namespace for accessibility reasons
  private static final String HOOK_CLASS = "java/lang/$Datadog$DefineHook";

  private static final String OBJECT_CLASS = "java/lang/Object";
  private static final String BYTEBUFFER_CLASS = "java/nio/ByteBuffer";
  private static final String LOOKUP_CLASS = "java/lang/invoke/MethodHandles$Lookup";
  private static final String CONSTANTCALLSITE_CLASS = "java/lang/invoke/ConstantCallSite";
  private static final String LOOKUP_DESCRIPTOR = "L" + LOOKUP_CLASS + ";";
  private static final String BOOTSTRAP_DESCRIPTOR =
      "("
          + LOOKUP_DESCRIPTOR
          + "Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
  private static final Handle BOOTSTRAP_HANDLE =
      new Handle(H_INVOKESTATIC, HOOK_CLASS, "bootstrap", BOOTSTRAP_DESCRIPTOR, false);

  private static final String BEFORE_DEFINE = "beforeDefine";
  private static final String BYTES_DESCRIPTOR = "(Ljava/lang/ClassLoader;[BII)V";
  private static final String BUFFER_DESCRIPTOR =
      "(Ljava/lang/ClassLoader;L" + BYTEBUFFER_CLASS + ";)V";

  private DefineHookGlueGenerator() {}

  /**
   * Generates the define-hook bridge, and writes it to the given location.
   *
   * @param resourcePath where to write resource files
   * @param javaPath where to write Java files
   * @throws IOException if the files cannot be written
   * @see GlueGenerator#main
   */
  public static void generateGlue(Path resourcePath, Path javaPath) throws IOException {
    List<String> lines = new ArrayList<>();
    classHeader(lines, "DefineHookGlue");
    lines.add("  /** Glue Id for HOOK */");
    lines.add("  String HOOK_ID = \"" + HOOK_CLASS.replace('/', '.') + "\";");
    lines.add("  /** Packed bytecode for HOOK */");
    lines.add("  String HOOK =");
    packBytecode(lines, generateHook());
    lines.add("}");
    Files.write(javaPath.resolve("DefineHookGlue.java"), lines, StandardCharsets.UTF_8);
  }

  /** Generates bytecode for the boot define-hook bridge. */
  static byte[] generateHook() {
    ClassWriter cw = new ClassWriter(COMPUTE_FRAMES);
    cw.visit(V1_8, ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, HOOK_CLASS, null, OBJECT_CLASS, null);

    cw.visitField(ACC_PRIVATE | ACC_STATIC | ACC_VOLATILE, "lookup", LOOKUP_DESCRIPTOR, null, null)
        .visitEnd();

    emitInitialize(cw);
    emitBeforeDefineBytes(cw);
    emitBeforeDefineBuffer(cw);
    emitBootstrapMethod(cw);

    cw.visitEnd();
    return cw.toByteArray();
  }

  /** Binds the observer lookup (first call wins) and links the forwarding call site. */
  private static void emitInitialize(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(
            ACC_PUBLIC | ACC_STATIC | ACC_SYNCHRONIZED,
            "initialize",
            "(" + LOOKUP_DESCRIPTOR + ")V",
            null,
            null);

    final Label alreadyInitialized = new Label();

    mv.visitCode();
    mv.visitFieldInsn(GETSTATIC, HOOK_CLASS, "lookup", LOOKUP_DESCRIPTOR);
    mv.visitJumpInsn(IFNONNULL, alreadyInitialized);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(PUTSTATIC, HOOK_CLASS, "lookup", LOOKUP_DESCRIPTOR);

    // link the forwarding call site now, with a call the observer ignores (no loader, no bytes)
    mv.visitInsn(ACONST_NULL);
    mv.visitInsn(ICONST_0);
    mv.visitIntInsn(NEWARRAY, T_BYTE);
    mv.visitInsn(ICONST_0);
    mv.visitInsn(ICONST_0);
    mv.visitMethodInsn(INVOKESTATIC, HOOK_CLASS, BEFORE_DEFINE, BYTES_DESCRIPTOR, false);

    mv.visitLabel(alreadyInitialized);
    mv.visitInsn(RETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** {@code try { observer.beforeDefine(loader, bytes, offset, length); } catch (Throwable) {}} */
  private static void emitBeforeDefineBytes(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(ACC_PUBLIC | ACC_STATIC, BEFORE_DEFINE, BYTES_DESCRIPTOR, null, null);

    final Label tryStart = new Label();
    final Label tryEnd = new Label();
    final Label handler = new Label();

    mv.visitCode();
    mv.visitTryCatchBlock(tryStart, tryEnd, handler, null);
    mv.visitLabel(tryStart);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitVarInsn(ALOAD, 1);
    mv.visitVarInsn(ILOAD, 2);
    mv.visitVarInsn(ILOAD, 3);
    mv.visitInvokeDynamicInsn(BEFORE_DEFINE, BYTES_DESCRIPTOR, BOOTSTRAP_HANDLE);
    mv.visitLabel(tryEnd);
    mv.visitInsn(RETURN);
    mv.visitLabel(handler);
    mv.visitInsn(POP);
    mv.visitInsn(RETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /**
   * Forwards direct buffers as a copy of their remaining bytes; heap buffers are ignored, because
   * the JDK forwards them to the byte[] overload of {@code defineClass}.
   */
  private static void emitBeforeDefineBuffer(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(ACC_PUBLIC | ACC_STATIC, BEFORE_DEFINE, BUFFER_DESCRIPTOR, null, null);

    final Label tryStart = new Label();
    final Label tryEnd = new Label();
    final Label handler = new Label();
    final Label done = new Label();

    // bytecode variables
    final int loader = 0;
    final int buffer = 1;
    final int view = 2;
    final int bytes = 3;

    mv.visitCode();
    mv.visitTryCatchBlock(tryStart, tryEnd, handler, null);
    mv.visitLabel(tryStart);

    // if (!buffer.isDirect()) return;
    mv.visitVarInsn(ALOAD, buffer);
    mv.visitMethodInsn(INVOKEVIRTUAL, BYTEBUFFER_CLASS, "isDirect", "()Z", false);
    mv.visitJumpInsn(IFEQ, done);

    // ByteBuffer view = buffer.duplicate(); byte[] bytes = new byte[view.remaining()];
    mv.visitVarInsn(ALOAD, buffer);
    mv.visitMethodInsn(
        INVOKEVIRTUAL, BYTEBUFFER_CLASS, "duplicate", "()L" + BYTEBUFFER_CLASS + ";", false);
    mv.visitVarInsn(ASTORE, view);
    mv.visitVarInsn(ALOAD, view);
    mv.visitMethodInsn(INVOKEVIRTUAL, BYTEBUFFER_CLASS, "remaining", "()I", false);
    mv.visitIntInsn(NEWARRAY, T_BYTE);
    mv.visitVarInsn(ASTORE, bytes);

    // view.get(bytes);
    mv.visitVarInsn(ALOAD, view);
    mv.visitVarInsn(ALOAD, bytes);
    mv.visitMethodInsn(
        INVOKEVIRTUAL, BYTEBUFFER_CLASS, "get", "([B)L" + BYTEBUFFER_CLASS + ";", false);
    mv.visitInsn(POP);

    // beforeDefine(loader, bytes, 0, bytes.length);
    mv.visitVarInsn(ALOAD, loader);
    mv.visitVarInsn(ALOAD, bytes);
    mv.visitInsn(ICONST_0);
    mv.visitVarInsn(ALOAD, bytes);
    mv.visitInsn(ARRAYLENGTH);
    mv.visitMethodInsn(INVOKESTATIC, HOOK_CLASS, BEFORE_DEFINE, BYTES_DESCRIPTOR, false);
    mv.visitLabel(tryEnd);

    mv.visitLabel(done);
    mv.visitInsn(RETURN);
    mv.visitLabel(handler);
    mv.visitInsn(POP);
    mv.visitInsn(RETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** Emits the bootstrap method that binds the observer to a constant call site. */
  private static void emitBootstrapMethod(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "bootstrap", BOOTSTRAP_DESCRIPTOR, null, null);

    // bytecode variables
    final int methodName = 1;
    final int methodType = 2;

    mv.visitCode();
    mv.visitTypeInsn(NEW, CONSTANTCALLSITE_CLASS);
    mv.visitInsn(DUP);
    mv.visitFieldInsn(GETSTATIC, HOOK_CLASS, "lookup", LOOKUP_DESCRIPTOR);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKEVIRTUAL, LOOKUP_CLASS, "lookupClass", "()Ljava/lang/Class;", false);
    mv.visitVarInsn(ALOAD, methodName);
    mv.visitVarInsn(ALOAD, methodType);
    mv.visitMethodInsn(
        INVOKEVIRTUAL,
        LOOKUP_CLASS,
        "findStatic",
        "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;",
        false);
    mv.visitMethodInsn(
        INVOKESPECIAL,
        CONSTANTCALLSITE_CLASS,
        "<init>",
        "(Ljava/lang/invoke/MethodHandle;)V",
        false);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }
}
