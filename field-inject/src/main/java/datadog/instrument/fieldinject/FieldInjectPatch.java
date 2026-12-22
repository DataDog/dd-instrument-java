/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static datadog.instrument.glue.ObjectStoreGlue.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.Arrays;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

/**
 * Verifies the hinted hierarchy and adds store fields, accessors and a directly declared marker.
 */
final class FieldInjectPatch {
  private final InjectableStores stores;
  private final String dispatchClass;
  private final String keyClass;
  private final String detachedKeyClass;

  FieldInjectPatch(InjectableStores stores, String dispatchClass, String keyClass) {
    this.stores = stores;
    this.dispatchClass = dispatchClass;
    this.keyClass = keyClass;
    this.detachedKeyClass = keyClass + "$Detached";
  }

  @Nullable
  byte[] inject(
      byte[] bytecode,
      @Nullable String expectedSuperName,
      @Nullable String[] expectedInterfaces,
      InjectDecision decision) {
    try {
      ClassReader reader = new ClassReader(bytecode);
      String[] interfaces = reader.getInterfaces();
      if ((expectedSuperName != null && !expectedSuperName.equals(reader.getSuperName()))
          || (expectedInterfaces != null && !Arrays.equals(expectedInterfaces, interfaces))) {
        return null;
      }
      for (String iface : interfaces) {
        if (keyClass.equals(iface) || detachedKeyClass.equals(iface)) {
          return null;
        }
      }
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      InjectionVisitor injector = new InjectionVisitor(writer, decision);
      // The outer visitor sees the original interfaces and members. Additions made by the
      // injector's visitEnd bypass it, so they cannot affect the preserved UID.
      ClassVisitor input = injector;
      if (decision.serializable && !"java/lang/Record".equals(reader.getSuperName())) {
        input = new SerialVersionUIDAdder(injector);
      }
      reader.accept(input, 0);
      return injector.conflict ? null : writer.toByteArray();
    } catch (Throwable ignore) {
      // If preserving serialization compatibility fails, discard the entire injection.
      return null;
    }
  }

  private final class InjectionVisitor extends ClassVisitor {
    private final InjectDecision decision;
    private String className;
    private String superName;
    private boolean frames;
    private boolean conflict;

    InjectionVisitor(ClassVisitor visitor, InjectDecision decision) {
      super(ASM9, visitor);
      this.decision = decision;
    }

    @Override
    public void visit(
        int version,
        int access,
        String name,
        String signature,
        String parent,
        String[] interfaces) {
      className = name;
      superName = parent;
      frames = (version & 0xFFFF) >= V1_6;
      String[] marked = Arrays.copyOf(interfaces, interfaces.length + 1);
      marked[interfaces.length] = decision.detached ? detachedKeyClass : keyClass;
      super.visit(version, access, name, signature, parent, marked);
    }

    @Override
    public FieldVisitor visitField(
        int access, String name, String descriptor, String signature, Object value) {
      conflict |= name.startsWith(FIELD_PREFIX);
      return super.visitField(access, name, descriptor, signature, value);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      conflict |= GET_ACCESSOR.equals(name) || PUT_ACCESSOR.equals(name);
      return super.visitMethod(access, name, descriptor, signature, exceptions);
    }

    @Override
    public void visitEnd() {
      if (!conflict) {
        int count = 0;
        for (long word : decision.declared) {
          count += Long.bitCount(word);
        }
        long[] sorted = new long[count];
        int index = 0;
        for (int store = 0; store < stores.storeCount(); store++) {
          if (FieldInjectDecider.has(decision.declared, store)) {
            super.visitField(
                    ACC_PRIVATE | ACC_VOLATILE | ACC_TRANSIENT | ACC_SYNTHETIC,
                    FIELD_PREFIX + store,
                    "Ljava/lang/Object;",
                    null,
                    null)
                .visitEnd();
            sorted[index++] = ((long) stores.storeId(store) << 32) | (store & 0xFFFFFFFFL);
          }
        }
        Arrays.sort(sorted);
        accessor(sorted, false);
        accessor(sorted, true);
      }
      super.visitEnd();
    }

    private void accessor(long[] sorted, boolean put) {
      String method = put ? PUT_ACCESSOR : GET_ACCESSOR;
      String descriptor = put ? PUT_ACCESSOR_DESCRIPTOR : GET_ACCESSOR_DESCRIPTOR;
      MethodVisitor mv =
          super.visitMethod(ACC_PUBLIC | ACC_SYNTHETIC, method, descriptor, null, null);
      int[] ids = new int[sorted.length];
      Label[] cases = new Label[sorted.length];
      for (int i = 0; i < sorted.length; i++) {
        ids[i] = (int) (sorted[i] >> 32);
        cases[i] = new Label();
      }
      Label fallback = new Label();
      mv.visitCode();
      mv.visitVarInsn(ILOAD, 1);
      mv.visitLookupSwitchInsn(fallback, ids, cases);
      for (int i = 0; i < sorted.length; i++) {
        mv.visitLabel(cases[i]);
        if (frames) {
          mv.visitFrame(F_SAME, 0, null, 0, null);
        }
        mv.visitVarInsn(ALOAD, 0);
        if (put) {
          mv.visitVarInsn(ALOAD, 2);
        }
        mv.visitFieldInsn(
            put ? PUTFIELD : GETFIELD,
            className,
            FIELD_PREFIX + (int) sorted[i],
            "Ljava/lang/Object;");
        mv.visitInsn(put ? RETURN : ARETURN);
      }
      mv.visitLabel(fallback);
      if (frames) {
        mv.visitFrame(F_SAME, 0, null, 0, null);
      }
      mv.visitVarInsn(ALOAD, 0);
      mv.visitVarInsn(ILOAD, 1);
      if (put) {
        mv.visitVarInsn(ALOAD, 2);
      }
      if (decision.delegateToSuper) {
        mv.visitMethodInsn(INVOKESPECIAL, superName, method, descriptor, false);
      } else {
        mv.visitMethodInsn(
            INVOKESTATIC,
            dispatchClass,
            put ? "weakPut" : "weakGet",
            put
                ? "(Ljava/lang/Object;ILjava/lang/Object;)V"
                : "(Ljava/lang/Object;I)Ljava/lang/Object;",
            false);
      }
      mv.visitInsn(put ? RETURN : ARETURN);
      mv.visitMaxs(-1, -1);
      mv.visitEnd();
    }
  }
}
