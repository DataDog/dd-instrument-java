/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SimpleRemapper;

/** Generates local and bootstrap object-store dispatch. */
final class ObjectStoreGlueGenerator {
  // generated dispatch glue
  private static final String KEY_CLASS = "datadog/instrument/fieldinject/KeyWithValue";
  private static final String DISPATCH_CLASS = "datadog/instrument/fieldinject/ObjectStoreDispatch";

  // bootstrap glue must be located inside the java.lang namespace for accessibility reasons
  private static final String BOOT_KEY_CLASS = "java/lang/$Datadog$KeyWithValue";
  private static final String BOOT_DISPATCH_CLASS = "java/lang/$Datadog$ObjectStoreDispatch";

  // fallback dispatch target
  private static final String GLOBALOBJECTSTORE_CLASS =
      "datadog/instrument/fieldinject/GlobalObjectStore";

  private static final String OBJECT_CLASS = "java/lang/Object";
  private static final String FUNCTION_CLASS = "java/util/function/Function";
  private static final String LOOKUP_CLASS = "java/lang/invoke/MethodHandles$Lookup";
  private static final String LOOKUP_DESCRIPTOR = "L" + LOOKUP_CLASS + ";";
  private static final String BOOTSTRAP_DESCRIPTOR =
      "("
          + LOOKUP_DESCRIPTOR
          + "Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";

  private static final String INJECTED_STORE_MARKER = "__dd_instrument$";

  private static final String GET_ACCESSOR = "$get$" + INJECTED_STORE_MARKER;
  private static final String PUT_ACCESSOR = "$put$" + INJECTED_STORE_MARKER;
  private static final String GET_ACCESSOR_DESCRIPTOR = "(I)L" + OBJECT_CLASS + ";";
  private static final String PUT_ACCESSOR_DESCRIPTOR = "(IL" + OBJECT_CLASS + ";)V";

  private static final String GET_DESCRIPTOR = "(L" + OBJECT_CLASS + ";I)L" + OBJECT_CLASS + ";";
  private static final String PUT_DESCRIPTOR = "(L" + OBJECT_CLASS + ";IL" + OBJECT_CLASS + ";)V";
  private static final String GETORPUT_DESCRIPTOR =
      "(L" + OBJECT_CLASS + ";IL" + OBJECT_CLASS + ";)L" + OBJECT_CLASS + ";";
  private static final String GETORCOMPUTE_DESCRIPTOR =
      "(L" + OBJECT_CLASS + ";IL" + FUNCTION_CLASS + ";)L" + OBJECT_CLASS + ";";
  private static final String REMOVE_DESCRIPTOR = "(L" + OBJECT_CLASS + ";I)L" + OBJECT_CLASS + ";";

  private static final String FUNCTION_APPLY_DESCRIPTOR =
      "(L" + OBJECT_CLASS + ";)L" + OBJECT_CLASS + ";";

  private ObjectStoreGlueGenerator() {}

  /**
   * Generates glue to dispatch field-injected values, and writes it to the given location.
   *
   * @param resourcePath where to write resource files
   * @param javaPath where to write Java files
   * @throws IOException if the files cannot be written
   * @see GlueGenerator#main
   */
  public static void generateGlue(Path resourcePath, Path javaPath) throws IOException {
    byte[] keyWithValueBytecode = generateKey();
    byte[] objectStoreDispatchBytecode = generateLocalDispatch();

    // first generate dispatch glue for the field-inject package
    Path fieldInjectPackagePath = resourcePath.resolveSibling("fieldinject");
    Files.createDirectories(fieldInjectPackagePath);
    writeClassResource(fieldInjectPackagePath, KEY_CLASS, keyWithValueBytecode);
    writeClassResource(fieldInjectPackagePath, DISPATCH_CLASS, objectStoreDispatchBytecode);

    // generate bootstrap dispatch glue that binds fallback calls via invokedynamic
    Remapper remapper = bootRemapper();
    List<String> lines = new ArrayList<>();
    classHeader(lines, "ObjectStoreGlue");
    packGlue(lines, "KEY", BOOT_KEY_CLASS, relocate(remapper, keyWithValueBytecode));
    packGlue(
        lines,
        "DISPATCH",
        BOOT_DISPATCH_CLASS,
        generateBootDispatch(objectStoreDispatchBytecode, remapper));
    lines.add("}");
    Files.write(javaPath.resolve("ObjectStoreGlue.java"), lines, StandardCharsets.UTF_8);
  }

  private static Remapper bootRemapper() {
    Map<String, String> renames = new HashMap<>();
    renames.put(KEY_CLASS, BOOT_KEY_CLASS);
    renames.put(DISPATCH_CLASS, BOOT_DISPATCH_CLASS);
    return new SimpleRemapper(ASM9, renames);
  }

  /** Generates bytecode for the {@code KeyWithValue} marker interface. */
  static byte[] generateKey() {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(
        V1_8,
        ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT | ACC_SYNTHETIC,
        KEY_CLASS,
        null,
        OBJECT_CLASS,
        null);
    cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, GET_ACCESSOR, GET_ACCESSOR_DESCRIPTOR, null, null)
        .visitEnd();
    cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, PUT_ACCESSOR, PUT_ACCESSOR_DESCRIPTOR, null, null)
        .visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** Generates bytecode for {@code ObjectStoreDispatch}. */
  static byte[] generateLocalDispatch() {
    ClassWriter cw = new ClassWriter(COMPUTE_FRAMES);
    cw.visit(
        V1_8, ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, DISPATCH_CLASS, null, OBJECT_CLASS, null);

    // no constructor: this class is only ever used via its static dispatch methods

    // simple two-way dispatch: fast path calls the accessor directly, otherwise fall back
    generateCheckedDispatch(cw, "get", GET_DESCRIPTOR);
    generateCheckedDispatch(cw, "put", PUT_DESCRIPTOR);

    // double-checked get-then-put dispatch, shared by getOrPut/getOrCompute/remove
    generateDoubleCheckedDispatch(
        cw, "getOrPut", GETORPUT_DESCRIPTOR, mv -> mv.visitVarInsn(ALOAD, 2));
    generateDoubleCheckedDispatch(
        cw,
        "getOrCompute",
        GETORCOMPUTE_DESCRIPTOR,
        mv -> {
          mv.visitVarInsn(ALOAD, 2);
          mv.visitVarInsn(ALOAD, 0);
          mv.visitMethodInsn(
              INVOKEINTERFACE, FUNCTION_CLASS, "apply", FUNCTION_APPLY_DESCRIPTOR, true);
        });
    generateDoubleCheckedDispatch(cw, "remove", REMOVE_DESCRIPTOR, mv -> mv.visitInsn(ACONST_NULL));

    // pass-through access to clean-up method
    generateForwardDispatch(cw, "removeStaleEntries", "removeStaleEntries", "()I");

    // weakGet/weakPut skip the fast-path accessor and always go straight to the global store
    generateForwardDispatch(cw, "weakGet", "get", GET_DESCRIPTOR);
    generateForwardDispatch(cw, "weakPut", "put", PUT_DESCRIPTOR);

    cw.visitEnd();
    return cw.toByteArray();
  }

  /** Relocates dispatch and rewrites fallbacks to {@code invokedynamic}. */
  private static byte[] generateBootDispatch(byte[] local, Remapper remapper) {
    ClassWriter cw = new ClassWriter(0);
    Handle bootstrap =
        new Handle(H_INVOKESTATIC, BOOT_DISPATCH_CLASS, "bootstrap", BOOTSTRAP_DESCRIPTOR, false);
    new ClassReader(local)
        .accept(
            new ClassRemapper(
                new ClassVisitor(ASM9, cw) {
                  @Override
                  public MethodVisitor visitMethod(
                      int access,
                      String name,
                      String descriptor,
                      String signature,
                      String[] exceptions) {
                    return new MethodVisitor(
                        ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                      @Override
                      public void visitMethodInsn(
                          int opcode,
                          String owner,
                          String name,
                          String descriptor,
                          boolean isInterface) {
                        if (opcode == INVOKESTATIC && GLOBALOBJECTSTORE_CLASS.equals(owner)) {
                          super.visitInvokeDynamicInsn(name, descriptor, bootstrap);
                        } else {
                          super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                        }
                      }
                    };
                  }

                  @Override
                  public void visitEnd() {}
                },
                remapper),
            0);
    generateBootstrap(cw);
    cw.visitEnd();
    return cw.toByteArray();
  }

  /**
   * Generates bootstrap initialization and linkage.
   *
   * <p>Inject the glue, then initialize it with a lookup scoped to the {@code GlobalObjectStore}.
   * Wait for initialization to succeed before you redirect {@code ObjectStore} or call dispatch.
   *
   * <p>The first binding is permanent. Initialization links all fallback sites before it returns.
   * It links {@code remove} before {@code getOrCompute} so cleanup needs no further linkage.
   */
  private static void generateBootstrap(ClassWriter cw) {
    cw.visitField(
            ACC_PRIVATE | ACC_STATIC | ACC_VOLATILE, "globalLookup", LOOKUP_DESCRIPTOR, null, null)
        .visitEnd();
    cw.visitField(ACC_PRIVATE | ACC_STATIC, "linked", "Z", null, null).visitEnd();

    // keep the first binding so later initialization cannot split the call sites across stores
    MethodVisitor mv =
        cw.visitMethod(
            ACC_PUBLIC | ACC_STATIC | ACC_SYNCHRONIZED,
            "initialize",
            "(" + LOOKUP_DESCRIPTOR + ")V",
            null,
            null);
    mv.visitCode();
    Label bound = new Label();
    mv.visitFieldInsn(GETSTATIC, BOOT_DISPATCH_CLASS, "globalLookup", LOOKUP_DESCRIPTOR);
    mv.visitJumpInsn(IFNONNULL, bound);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(PUTSTATIC, BOOT_DISPATCH_CLASS, "globalLookup", LOOKUP_DESCRIPTOR);
    mv.visitLabel(bound);
    mv.visitFrame(F_SAME, 0, null, 0, null);

    Label initialized = new Label();
    mv.visitFieldInsn(GETSTATIC, BOOT_DISPATCH_CLASS, "linked", "Z");
    mv.visitJumpInsn(IFNE, initialized);

    // link every actual fallback instruction before ObjectStore is redirected to this glue,
    // null writes leave the store untouched; getOrCompute's identity result is removed last
    mv.visitTypeInsn(NEW, OBJECT_CLASS);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false);
    mv.visitVarInsn(ASTORE, 1);
    emitPrelinkCall(mv, "put", PUT_DESCRIPTOR);
    emitPrelinkCall(mv, "get", GET_DESCRIPTOR);
    emitPrelinkCall(mv, "getOrPut", GETORPUT_DESCRIPTOR);
    emitPrelinkCall(mv, "weakGet", GET_DESCRIPTOR);
    emitPrelinkCall(mv, "weakPut", PUT_DESCRIPTOR);
    // pre-link remove so linkage failures can't leave getOrCompute's temporary entry behind
    emitPrelinkCall(mv, "remove", REMOVE_DESCRIPTOR);
    emitPrelinkCall(mv, "removeStaleEntries", "()I");
    emitPrelinkCall(mv, "getOrCompute", GETORCOMPUTE_DESCRIPTOR);
    // finally remove the temporary entry from the store through the already-linked fallback
    emitPrelinkCall(mv, "remove", REMOVE_DESCRIPTOR);

    // leave linked unset on failure so later calls fail again rather than report success
    mv.visitInsn(ICONST_1);
    mv.visitFieldInsn(PUTSTATIC, BOOT_DISPATCH_CLASS, "linked", "Z");
    mv.visitLabel(initialized);
    mv.visitFrame(F_SAME, 0, null, 0, null);
    mv.visitInsn(RETURN);
    mv.visitMaxs(3, 2);
    mv.visitEnd();

    // use the stored lookup to bind each fallback by name and type in a ConstantCallSite
    mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "bootstrap", BOOTSTRAP_DESCRIPTOR, null, null);
    mv.visitCode();
    mv.visitTypeInsn(NEW, "java/lang/invoke/ConstantCallSite");
    mv.visitInsn(DUP);
    mv.visitFieldInsn(GETSTATIC, BOOT_DISPATCH_CLASS, "globalLookup", LOOKUP_DESCRIPTOR);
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
    mv.visitMaxs(6, 3);
    mv.visitEnd();
  }

  /** Calls a dispatch method on the temporary key in local 1 to link its fallback instruction. */
  private static void emitPrelinkCall(MethodVisitor mv, String method, String descriptor) {
    Type[] args = Type.getArgumentTypes(descriptor);
    if (args.length > 0) {
      mv.visitVarInsn(ALOAD, 1);
      mv.visitInsn(ICONST_0);
      if (args.length > 2) {
        if (FUNCTION_CLASS.equals(args[2].getInternalName())) {
          mv.visitMethodInsn(
              INVOKESTATIC, FUNCTION_CLASS, "identity", "()Ljava/util/function/Function;", true);
        } else {
          mv.visitInsn(ACONST_NULL);
        }
      }
    }
    mv.visitMethodInsn(INVOKESTATIC, BOOT_DISPATCH_CLASS, method, descriptor, false);
    if (Type.getReturnType(descriptor).getSort() != Type.VOID) {
      mv.visitInsn(POP);
    }
  }

  /** Whether the descriptor takes a value or a mapping function after the key and store ID. */
  private static boolean hasValueArg(String descriptor) {
    return Type.getArgumentTypes(descriptor).length > 2;
  }

  /** Generates a method that unconditionally delegates to {@code GlobalObjectStore}. */
  private static void generateForwardDispatch(
      ClassWriter cw, String method, String forwardMethod, String descriptor) {
    final MethodVisitor mv =
        cw.visitMethod(ACC_PUBLIC | ACC_STATIC, method, descriptor, null, null);

    mv.visitCode();
    emitFallback(mv, forwardMethod, descriptor, 0);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** Generates a getter or putter that dispatches to the fast-path accessor or the fallback. */
  private static void generateCheckedDispatch(ClassWriter cw, String method, String descriptor) {
    final boolean hasValueArg = hasValueArg(descriptor);
    final int returnOpcode = Type.getReturnType(descriptor).getOpcode(IRETURN);
    final String accessorMethod = hasValueArg ? PUT_ACCESSOR : GET_ACCESSOR;
    final String accessorDescriptor =
        hasValueArg ? PUT_ACCESSOR_DESCRIPTOR : GET_ACCESSOR_DESCRIPTOR;

    final MethodVisitor mv =
        cw.visitMethod(ACC_PUBLIC | ACC_STATIC, method, descriptor, null, null);

    final Label fallback = new Label();

    mv.visitCode();
    emitInstanceOfCheck(mv, fallback);

    // fast path: ((KeyWithValue) key).accessorMethod(storeId[, value])
    mv.visitTypeInsn(CHECKCAST, KEY_CLASS);
    mv.visitVarInsn(ILOAD, 1);
    if (hasValueArg) {
      mv.visitVarInsn(ALOAD, 2);
    }
    mv.visitMethodInsn(INVOKEINTERFACE, KEY_CLASS, accessorMethod, accessorDescriptor, true);
    mv.visitInsn(returnOpcode);

    mv.visitLabel(fallback);
    emitFallback(mv, method, descriptor, 1);

    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /**
   * Generates the double-checked get/put dispatch shared by {@code getOrPut}, {@code getOrCompute}
   * and {@code remove}; {@code valueToStore} emits the value to put on the slow path.
   */
  private static void generateDoubleCheckedDispatch(
      ClassWriter cw, String method, String descriptor, Consumer<MethodVisitor> valueToStore) {

    final boolean hasValueArg = hasValueArg(descriptor);
    final int accessorLocal = hasValueArg ? 3 : 2;
    final int existingLocal = accessorLocal + 1;
    // getOrPut and getOrCompute return the newly stored value when they write,
    // remove stores null in a separate slot so it can return the previous value
    final int storedLocal = hasValueArg ? existingLocal : existingLocal + 1;
    final int skipToReturnOpcode = hasValueArg ? IFNONNULL : IFNULL;

    final MethodVisitor mv =
        cw.visitMethod(ACC_PUBLIC | ACC_STATIC, method, descriptor, null, null);

    final Label fallback = new Label();
    final Label returnExisting = new Label();
    final Label skipPut = new Label();
    final Label monitorEntered = new Label();
    final Label monitorExited = new Label();
    final Label unlockAndRethrow = new Label();

    mv.visitCode();
    mv.visitTryCatchBlock(monitorEntered, monitorExited, unlockAndRethrow, null);

    emitInstanceOfCheck(mv, fallback);

    // KeyWithValue accessor = (KeyWithValue) key;
    mv.visitTypeInsn(CHECKCAST, KEY_CLASS);
    mv.visitVarInsn(ASTORE, accessorLocal);

    // Object existing = accessor.$get$__dd_instrument$(storeId);
    emitAccessorGet(mv, accessorLocal, existingLocal);

    // if (existing [is/isn't] null) return existing;
    mv.visitVarInsn(ALOAD, existingLocal);
    mv.visitJumpInsn(skipToReturnOpcode, returnExisting);

    // synchronized (accessor) {
    mv.visitVarInsn(ALOAD, accessorLocal);
    mv.visitInsn(MONITORENTER);
    mv.visitLabel(monitorEntered);

    // existing = accessor.$get$__dd_instrument$(storeId); (recheck under the lock)
    emitAccessorGet(mv, accessorLocal, existingLocal);

    mv.visitVarInsn(ALOAD, existingLocal);
    mv.visitJumpInsn(skipToReturnOpcode, skipPut);

    // stored = <valueToStore>; accessor.$put$__dd_instrument$(storeId, stored);
    valueToStore.accept(mv);
    mv.visitVarInsn(ASTORE, storedLocal);
    mv.visitVarInsn(ALOAD, accessorLocal);
    mv.visitVarInsn(ILOAD, 1);
    mv.visitVarInsn(ALOAD, storedLocal);
    mv.visitMethodInsn(INVOKEINTERFACE, KEY_CLASS, PUT_ACCESSOR, PUT_ACCESSOR_DESCRIPTOR, true);

    mv.visitLabel(skipPut);
    mv.visitVarInsn(ALOAD, accessorLocal);
    mv.visitInsn(MONITOREXIT);
    mv.visitLabel(monitorExited);
    mv.visitJumpInsn(GOTO, returnExisting);

    // } unlock and rethrow if anything above failed
    mv.visitLabel(unlockAndRethrow);
    mv.visitVarInsn(ALOAD, accessorLocal);
    mv.visitInsn(MONITOREXIT);
    mv.visitInsn(ATHROW);

    mv.visitLabel(returnExisting);
    mv.visitVarInsn(ALOAD, existingLocal);
    mv.visitInsn(ARETURN);

    mv.visitLabel(fallback);
    emitFallback(mv, method, descriptor, 1);

    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** Loads the remaining arguments, then calls the global store. */
  private static void emitFallback(
      MethodVisitor mv, String method, String descriptor, int loadedArguments) {
    Type[] arguments = Type.getArgumentTypes(descriptor);
    int local = 0;
    for (int i = 0; i < arguments.length; i++) {
      Type argument = arguments[i];
      if (i >= loadedArguments) {
        mv.visitVarInsn(argument.getOpcode(ILOAD), local);
      }
      local += argument.getSize();
    }
    mv.visitMethodInsn(INVOKESTATIC, GLOBALOBJECTSTORE_CLASS, method, descriptor, false);
    mv.visitInsn(Type.getReturnType(descriptor).getOpcode(IRETURN));
  }

  /**
   * Emits {@code if (!(key instanceof KeyWithValue)) goto notInjected;} leaving the key reference
   * on the stack, so callers don't need to reload it with {@code ALOAD 0}.
   */
  private static void emitInstanceOfCheck(MethodVisitor mv, Label notInjected) {
    mv.visitVarInsn(ALOAD, 0);
    mv.visitInsn(DUP);
    mv.visitTypeInsn(INSTANCEOF, KEY_CLASS);
    mv.visitJumpInsn(IFEQ, notInjected);
  }

  /** Emits {@code existing = accessor.$get$__dd_instrument$(storeId);} */
  private static void emitAccessorGet(MethodVisitor mv, int accessorLocal, int existingLocal) {
    mv.visitVarInsn(ALOAD, accessorLocal);
    mv.visitVarInsn(ILOAD, 1);
    mv.visitMethodInsn(INVOKEINTERFACE, KEY_CLASS, GET_ACCESSOR, GET_ACCESSOR_DESCRIPTOR, true);
    mv.visitVarInsn(ASTORE, existingLocal);
  }

  private static void packGlue(
      List<String> lines, String constantName, String internalName, byte[] bytecode) {
    lines.add("  /** Glue Id for " + constantName + " */");
    lines.add("  String " + constantName + "_ID = \"" + internalName.replace('/', '.') + "\";");
    lines.add("  /** Packed bytecode for " + constantName + " */");
    lines.add("  String " + constantName + " =");
    packBytecode(lines, bytecode);
  }

  /** Relocates the given bytecode with the given remapper. */
  private static byte[] relocate(Remapper remapper, byte[] originalBytecode) {
    ClassReader cr = new ClassReader(originalBytecode);
    ClassWriter cw = new ClassWriter(0);
    cr.accept(new ClassRemapper(cw, remapper), 0);
    return cw.toByteArray();
  }

  /** Writes the given bytecode as a resource class file under the given package path. */
  private static void writeClassResource(Path packagePath, String internalName, byte[] bytecode)
      throws IOException {
    String simpleName = internalName.substring(internalName.lastIndexOf('/') + 1);
    Files.write(packagePath.resolve(simpleName + ".class"), bytecode);
  }
}
