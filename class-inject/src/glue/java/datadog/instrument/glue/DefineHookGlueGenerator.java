/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.glue;

import static datadog.instrument.glue.GlueGenerator.classHeader;
import static datadog.instrument.glue.GlueGenerator.packBytecode;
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

/** Generates a bootstrap-visible, failure-contained bridge to the definition observer. */
final class DefineHookGlueGenerator {
  private static final String HOOK_CLASS = "java/lang/$Datadog$DefineHook";
  private static final String LOOKUP_CLASS = "java/lang/invoke/MethodHandles$Lookup";
  private static final String LOOKUP_DESCRIPTOR = "L" + LOOKUP_CLASS + ";";
  private static final String OBSERVER_DESCRIPTOR = "(Ljava/lang/ClassLoader;[BII)V";
  private static final String BOOTSTRAP_DESCRIPTOR =
      "("
          + LOOKUP_DESCRIPTOR
          + "Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";

  private DefineHookGlueGenerator() {}

  public static void generateGlue(Path resourcePath, Path javaPath) throws IOException {
    List<String> lines = new ArrayList<>();
    classHeader(lines, "DefineHookGlue");
    lines.add("  String HOOK_ID = \"" + HOOK_CLASS.replace('/', '.') + "\";");
    lines.add("  String HOOK =");
    packBytecode(lines, generateBytecode());
    lines.add("}");
    Files.write(javaPath.resolve("DefineHookGlue.java"), lines, StandardCharsets.UTF_8);
  }

  static byte[] generateBytecode() {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
    cw.visit(
        V1_8, ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, HOOK_CLASS, null, "java/lang/Object", null);
    cw.visitField(
            ACC_PRIVATE | ACC_STATIC | ACC_VOLATILE,
            "observerLookup",
            LOOKUP_DESCRIPTOR,
            null,
            null)
        .visitEnd();
    emitInitialize(cw);
    emitBootstrap(cw);
    emitBeforeDefine(cw, false);
    emitBeforeDefine(cw, true);
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static void emitInitialize(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(
            ACC_PUBLIC | ACC_STATIC | ACC_SYNCHRONIZED,
            "initialize",
            "(" + LOOKUP_DESCRIPTOR + ")V",
            null,
            null);
    Label initialized = new Label();
    mv.visitCode();
    mv.visitFieldInsn(GETSTATIC, HOOK_CLASS, "observerLookup", LOOKUP_DESCRIPTOR);
    mv.visitJumpInsn(IFNONNULL, initialized);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(PUTSTATIC, HOOK_CLASS, "observerLookup", LOOKUP_DESCRIPTOR);
    mv.visitLabel(initialized);
    mv.visitInsn(RETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  private static void emitBootstrap(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "bootstrap", BOOTSTRAP_DESCRIPTOR, null, null);
    mv.visitCode();
    mv.visitTypeInsn(NEW, "java/lang/invoke/ConstantCallSite");
    mv.visitInsn(DUP);
    mv.visitFieldInsn(GETSTATIC, HOOK_CLASS, "observerLookup", LOOKUP_DESCRIPTOR);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKEVIRTUAL, LOOKUP_CLASS, "lookupClass", "()Ljava/lang/Class;", false);
    mv.visitVarInsn(ALOAD, 1);
    mv.visitVarInsn(ALOAD, 2);
    mv.visitMethodInsn(
        INVOKEVIRTUAL,
        LOOKUP_CLASS,
        "findStatic",
        "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;",
        false);
    mv.visitMethodInsn(
        INVOKESPECIAL,
        "java/lang/invoke/ConstantCallSite",
        "<init>",
        "(Ljava/lang/invoke/MethodHandle;)V",
        false);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  private static void emitBeforeDefine(ClassWriter cw, boolean buffer) {
    MethodVisitor mv =
        cw.visitMethod(
            ACC_PUBLIC | ACC_STATIC,
            "beforeDefine",
            buffer ? "(Ljava/lang/ClassLoader;Ljava/nio/ByteBuffer;)V" : OBSERVER_DESCRIPTOR,
            null,
            null);
    Label start = new Label();
    Label end = new Label();
    Label failed = new Label();
    mv.visitCode();
    // Cover the entire entry point, including buffer inspection, allocation and indy linkage.
    mv.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
    mv.visitLabel(start);
    if (buffer) {
      mv.visitVarInsn(ALOAD, 1);
      mv.visitMethodInsn(INVOKEVIRTUAL, "java/nio/ByteBuffer", "isDirect", "()Z", false);
      mv.visitJumpInsn(IFEQ, end);
      mv.visitVarInsn(ALOAD, 1);
      mv.visitMethodInsn(
          INVOKEVIRTUAL, "java/nio/ByteBuffer", "duplicate", "()Ljava/nio/ByteBuffer;", false);
      mv.visitVarInsn(ASTORE, 2);
      mv.visitVarInsn(ALOAD, 2);
      mv.visitMethodInsn(INVOKEVIRTUAL, "java/nio/Buffer", "remaining", "()I", false);
      mv.visitIntInsn(NEWARRAY, T_BYTE);
      mv.visitVarInsn(ASTORE, 3);
      mv.visitVarInsn(ALOAD, 2);
      mv.visitVarInsn(ALOAD, 3);
      mv.visitMethodInsn(
          INVOKEVIRTUAL, "java/nio/ByteBuffer", "get", "([B)Ljava/nio/ByteBuffer;", false);
      mv.visitInsn(POP);
      mv.visitVarInsn(ALOAD, 0);
      mv.visitVarInsn(ALOAD, 3);
      mv.visitInsn(ICONST_0);
      mv.visitVarInsn(ALOAD, 3);
      mv.visitInsn(ARRAYLENGTH);
    } else {
      mv.visitVarInsn(ALOAD, 0);
      mv.visitVarInsn(ALOAD, 1);
      mv.visitVarInsn(ILOAD, 2);
      mv.visitVarInsn(ILOAD, 3);
    }
    mv.visitInvokeDynamicInsn(
        "beforeDefine",
        OBSERVER_DESCRIPTOR,
        new Handle(H_INVOKESTATIC, HOOK_CLASS, "bootstrap", BOOTSTRAP_DESCRIPTOR, false));
    mv.visitLabel(end);
    mv.visitInsn(RETURN);
    mv.visitLabel(failed);
    mv.visitInsn(POP);
    mv.visitInsn(RETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }
}
