/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Arrays;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Routes initial definitions and explicit redefinitions; registered non-retransformable. */
final class FieldInjectTransformer implements ClassFileTransformer {
  private final FieldInjectDecider decider;
  private final FieldInjectPatch patch;

  FieldInjectTransformer(FieldInjectDecider decider, FieldInjectPatch patch) {
    this.decider = decider;
    this.patch = patch;
  }

  @Override
  @Nullable
  public byte[] transform(
      @Nullable ClassLoader loader,
      @Nullable String name,
      @Nullable Class<?> redefined,
      @Nullable ProtectionDomain domain,
      byte[] bytes) {
    if (name == null) {
      return null;
    }
    try {
      if (redefined != null) {
        return redefine(loader, redefined, bytes);
      }
      ClassDefinitionContext context = ClassDefinitionContext.take(loader, name);
      InjectDecision decision;
      if (context != null && context.complete()) {
        decision = (InjectDecision) context.payload();
        if (decision == null) {
          return null;
        }
        return patch.inject(bytes, context.superName(), context.interfaces(), decision);
      }
      decision = decider.decideIncomplete(loader, ClassFile.header(bytes));
      return decision == null ? null : patch.inject(bytes, null, null, decision);
    } catch (Throwable ignore) {
      // Instrumentation must not prevent a class from being defined.
      return null;
    }
  }

  @Nullable
  private byte[] redefine(@Nullable ClassLoader loader, Class<?> type, byte[] bytes) {
    ClassHeader header = ClassFile.header(bytes);
    for (String iface : header.interfaces) {
      if (decider.keyClass.equals(iface) || decider.detachedKeyClass.equals(iface)) {
        return null;
      }
    }
    Class<?>[] realInterfaces = type.getInterfaces();
    boolean marked = false;
    boolean detached = false;
    for (Class<?> iface : realInterfaces) {
      String name = iface.getName();
      marked |= decider.keyName.equals(name);
      detached |= decider.detachedKeyName.equals(name);
    }
    if (!marked && !detached) {
      return null;
    }
    Class<?> parent = type.getSuperclass();
    InjectDecision decision;
    if (detached) {
      decision = decider.decideIncomplete(loader, header);
    } else {
      Class<?>[] originalInterfaces = new Class<?>[realInterfaces.length];
      int count = 0;
      for (Class<?> iface : realInterfaces) {
        String internal = iface.getName().replace('.', '/');
        for (String original : header.interfaces) {
          if (internal.equals(original)) {
            originalInterfaces[count++] = iface;
            break;
          }
        }
      }
      decision =
          decider.decision(
              loader,
              header.access,
              header.className,
              parent,
              Arrays.copyOf(originalInterfaces, count));
    }
    return decision == null
        ? null
        : patch.inject(
            bytes, parent == null ? null : parent.getName().replace('.', '/'), null, decision);
  }

  /** Resolves the observer, fallback, cache and bytecode generation paths before registration. */
  static void warmUp(FieldInjectDecider decider, FieldInjectPatch patch) {
    ClassWriter writer = new ClassWriter(0);
    String name = "datadog/instrument/fieldinject/FieldInjectionWarmup";
    writer.visit(
        V1_8, ACC_PUBLIC, name, null, "java/lang/Object", new String[] {"java/io/Serializable"});
    writer.visitField(ACC_PRIVATE, "warm", "Ljava/lang/Object;", null, null).visitEnd();
    MethodVisitor init = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(1, 1);
    init.visitEnd();
    writer.visitEnd();
    byte[] bytes = writer.toByteArray();
    ClassLoader loader = FieldInjectTransformer.class.getClassLoader();
    ClassDefinitionContext.take(loader, name);
    decider.decision(
        loader, ACC_PUBLIC, name, Object.class, new Class<?>[] {java.io.Serializable.class});
    decider.decideIncomplete(loader, ClassFile.header(bytes));
    patch.inject(
        bytes,
        "java/lang/Object",
        new String[] {"java/io/Serializable"},
        new InjectDecision(new long[] {1}, false, true, true));
    patch.inject(
        bytes,
        "java/lang/Object",
        new String[] {"java/io/Serializable"},
        new InjectDecision(new long[] {1}, true, false, true));
  }
}
