/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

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
 * Applies an {@link InjectDecision} to a class-file: one field per declared store, accessors that
 * switch on the declared store ids, and the marker interface. Never loads classes.
 */
final class FieldInjectPatch {

  /** Prefix of injected store fields; the suffix is the store ordinal. */
  static final String STORE_FIELD_PREFIX = "__datadogStore$";

  // accessor names and descriptors, as declared by the generated KeyWithValue
  static final String GET_ACCESSOR = "$get$__dd_instrument$";
  static final String PUT_ACCESSOR = "$put$__dd_instrument$";
  static final String GET_ACCESSOR_DESCRIPTOR = "(I)Ljava/lang/Object;";
  static final String PUT_ACCESSOR_DESCRIPTOR = "(ILjava/lang/Object;)V";

  // weak-store fallbacks on the selected dispatch class
  private static final String WEAK_GET_DESCRIPTOR = "(Ljava/lang/Object;I)Ljava/lang/Object;";
  private static final String WEAK_PUT_DESCRIPTOR = "(Ljava/lang/Object;ILjava/lang/Object;)V";

  private static final String OBJECT_DESCRIPTOR = "Ljava/lang/Object;";
  private static final int FIELD_ACCESS =
      ACC_PRIVATE | ACC_VOLATILE | ACC_TRANSIENT | ACC_SYNTHETIC;
  private static final int ACCESSOR_ACCESS = ACC_PUBLIC | ACC_SYNTHETIC;

  private final InjectableStores stores;
  private final String dispatchClass;
  private final String keyClass;
  private final String detachedClass;

  /**
   * @param stores the injectable stores
   * @param dispatchClass internal name of the selected dispatch class
   * @param keyClass internal name of the {@code KeyWithValue} copy matching the dispatch
   */
  FieldInjectPatch(InjectableStores stores, String dispatchClass, String keyClass) {
    this.stores = stores;
    this.dispatchClass = dispatchClass;
    this.keyClass = keyClass;
    this.detachedClass = keyClass + "$Detached";
  }

  /**
   * Injects the decided stores into the class-file.
   *
   * @param bytecode the class-file
   * @param expectedSuperName the superclass the decision assumed; {@code null} to skip the check
   * @param expectedInterfaces the interfaces the decision assumed; {@code null} to skip the check
   * @param decision the decision
   * @return the injected class-file; {@code null} to leave the class unchanged
   */
  @Nullable
  byte[] inject(
      byte[] bytecode,
      @Nullable String expectedSuperName,
      @Nullable String[] expectedInterfaces,
      InjectDecision decision) {
    ClassReader cr = new ClassReader(bytecode);
    // verify the hierarchy the decision was made for
    if (expectedSuperName != null && !expectedSuperName.equals(cr.getSuperName())) {
      return null;
    }
    String[] interfaces = cr.getInterfaces();
    if (expectedInterfaces != null && !Arrays.equals(expectedInterfaces, interfaces)) {
      return null;
    }
    // already injected: never add duplicates
    for (String iface : interfaces) {
      if (iface.equals(keyClass) || iface.equals(detachedClass)) {
        return null;
      }
    }
    ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
    Injector injector = new Injector(cw, decision);
    cr.accept(injector, 0);
    return injector.conflict ? null : cw.toByteArray();
  }

  /** Adds the marker, fields and accessors, unless the class declares a reserved member. */
  private final class Injector extends ClassVisitor {
    private final InjectDecision decision;
    private int version;
    private String className;
    private String superName;
    private boolean preserveUid;
    boolean conflict;

    /** Sees the class as received, before our marker and members, to compute its default UID. */
    @Nullable private final SerialVersionUIDAdder uidAdder;

    Injector(ClassVisitor cv, InjectDecision decision) {
      super(ASM9, cv);
      this.decision = decision;
      // the adder only records what it sees; its own output goes nowhere
      this.uidAdder =
          decision.serializable ? new SerialVersionUIDAdder(ASM9, new ClassVisitor(ASM9) {}) : null;
    }

    @Override
    public void visit(
        int version,
        int access,
        String name,
        String signature,
        String superName,
        String[] interfaces) {
      this.version = version;
      this.className = name;
      this.superName = superName;
      // enums and records have fixed UIDs (a record without one reports 0L)
      this.preserveUid =
          uidAdder != null && (access & ACC_ENUM) == 0 && !"java/lang/Record".equals(superName);
      if (uidAdder != null) {
        uidAdder.visit(version, access, name, signature, superName, interfaces);
      }
      String[] marked = Arrays.copyOf(interfaces, interfaces.length + 1);
      marked[interfaces.length] = decision.detached ? detachedClass : keyClass;
      super.visit(version, access, name, signature, superName, marked);
    }

    @Override
    public FieldVisitor visitField(
        int access, String name, String descriptor, String signature, Object value) {
      if (name.startsWith(STORE_FIELD_PREFIX)) {
        conflict = true;
      }
      if (uidAdder != null) {
        uidAdder.visitField(access, name, descriptor, signature, value);
      }
      return super.visitField(access, name, descriptor, signature, value);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      if (name.equals(GET_ACCESSOR) || name.equals(PUT_ACCESSOR)) {
        conflict = true;
      }
      if (uidAdder != null) {
        uidAdder.visitMethod(access, name, descriptor, signature, exceptions);
      }
      return super.visitMethod(access, name, descriptor, signature, exceptions);
    }

    @Override
    public void visitInnerClass(String name, String outerName, String innerName, int access) {
      if (uidAdder != null) {
        uidAdder.visitInnerClass(name, outerName, innerName, access);
      }
      super.visitInnerClass(name, outerName, innerName, access);
    }

    @Override
    public void visitEnd() {
      if (!conflict && preserveUid && !uidAdder.hasSVUID()) {
        try {
          long uid = uidAdder.computeSVUID();
          super.visitField(ACC_STATIC | ACC_FINAL, "serialVersionUID", "J", null, uid).visitEnd();
        } catch (Throwable e) {
          // never change serialization compatibility: leave the class uninjected
          conflict = true;
        }
      }
      if (!conflict) {
        int[] ordinals = declaredOrdinals();
        for (int ordinal : ordinals) {
          super.visitField(
                  FIELD_ACCESS, STORE_FIELD_PREFIX + ordinal, OBJECT_DESCRIPTOR, null, null)
              .visitEnd();
        }
        // lookupswitch keys must be sorted by store id
        int[] ids = new int[ordinals.length];
        for (int i = 0; i < ordinals.length; i++) {
          ids[i] = stores.storeId(ordinals[i]);
        }
        Integer[] order = new Integer[ordinals.length];
        for (int i = 0; i < order.length; i++) {
          order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Integer.compare(ids[a], ids[b]));
        int[] sortedIds = new int[ordinals.length];
        String[] sortedFields = new String[ordinals.length];
        for (int i = 0; i < order.length; i++) {
          sortedIds[i] = ids[order[i]];
          sortedFields[i] = STORE_FIELD_PREFIX + ordinals[order[i]];
        }
        emitAccessor(false, sortedIds, sortedFields);
        emitAccessor(true, sortedIds, sortedFields);
      }
      super.visitEnd();
    }

    private int[] declaredOrdinals() {
      long[] declared = decision.declared;
      int count = 0;
      for (long word : declared) {
        count += Long.bitCount(word);
      }
      int[] ordinals = new int[count];
      int n = 0;
      for (int w = 0; w < declared.length; w++) {
        for (long word = declared[w]; word != 0; word &= word - 1) {
          ordinals[n++] = (w << 6) + Long.numberOfTrailingZeros(word);
        }
      }
      return ordinals;
    }

    /** Switches on the store id: declared ids use their own field, others the default. */
    private void emitAccessor(boolean put, int[] ids, String[] fields) {
      MethodVisitor mv =
          super.visitMethod(
              ACCESSOR_ACCESS,
              put ? PUT_ACCESSOR : GET_ACCESSOR,
              put ? PUT_ACCESSOR_DESCRIPTOR : GET_ACCESSOR_DESCRIPTOR,
              null,
              null);
      mv.visitCode();
      Label fallback = new Label();
      Label[] cases = new Label[ids.length];
      for (int i = 0; i < cases.length; i++) {
        cases[i] = new Label();
      }
      mv.visitVarInsn(ILOAD, 1);
      mv.visitLookupSwitchInsn(fallback, ids, cases);
      for (int i = 0; i < cases.length; i++) {
        mv.visitLabel(cases[i]);
        frame(mv);
        mv.visitVarInsn(ALOAD, 0);
        if (put) {
          mv.visitVarInsn(ALOAD, 2);
          mv.visitFieldInsn(PUTFIELD, className, fields[i], OBJECT_DESCRIPTOR);
          mv.visitInsn(RETURN);
        } else {
          mv.visitFieldInsn(GETFIELD, className, fields[i], OBJECT_DESCRIPTOR);
          mv.visitInsn(ARETURN);
        }
      }
      mv.visitLabel(fallback);
      frame(mv);
      mv.visitVarInsn(ALOAD, 0);
      mv.visitVarInsn(ILOAD, 1);
      if (put) {
        mv.visitVarInsn(ALOAD, 2);
      }
      if (decision.delegateToSuper) {
        mv.visitMethodInsn(
            INVOKESPECIAL,
            superName,
            put ? PUT_ACCESSOR : GET_ACCESSOR,
            put ? PUT_ACCESSOR_DESCRIPTOR : GET_ACCESSOR_DESCRIPTOR,
            false);
      } else {
        mv.visitMethodInsn(
            INVOKESTATIC,
            dispatchClass,
            put ? "weakPut" : "weakGet",
            put ? WEAK_PUT_DESCRIPTOR : WEAK_GET_DESCRIPTOR,
            false);
      }
      mv.visitInsn(put ? RETURN : ARETURN);
      mv.visitMaxs(0, 0);
      mv.visitEnd();
    }

    /** Every branch target has the method's initial locals and an empty stack. */
    private void frame(MethodVisitor mv) {
      if ((version & 0xFFFF) >= V1_6) {
        mv.visitFrame(F_SAME, 0, null, 0, null);
      }
    }
  }
}
