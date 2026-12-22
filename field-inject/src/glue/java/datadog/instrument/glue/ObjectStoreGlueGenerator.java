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
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SimpleRemapper;

/**
 * Generates key-accessor interfaces and dispatch methods for field-injected object stores. Local
 * bytecode is written as class resources. Bootstrap bytecode is encoded as ISO-8859-1 strings and
 * written as constants inside a Java class at build-time.
 *
 * <p>At runtime the bootstrap glue is decoded and injected into the bootstrap class-loader. Its
 * fallback calls bind to the original {@code GlobalObjectStore} through constant call sites.
 *
 * <p>Both versions share the same emitters; bootstrap names are relocated into {@code java.lang}
 * for accessibility reasons.
 */
final class ObjectStoreGlueGenerator {
  // generated dispatch glue
  private static final String KEY_CLASS = "datadog/instrument/fieldinject/KeyWithValue";
  private static final String DISPATCH_CLASS = "datadog/instrument/fieldinject/ObjectStoreDispatch";

  // bootstrap glue must be located inside the java.lang namespace for accessibility reasons
  private static final String BOOT_KEY_CLASS = "java/lang/$Datadog$KeyWithValue";
  private static final String BOOT_DISPATCH_CLASS = "java/lang/$Datadog$ObjectStoreDispatch";

  // fallback dispatch target
  private static final String GLOBAL_STORE_CLASS =
      "datadog/instrument/fieldinject/GlobalObjectStore";

  private static final String OBJECT_CLASS = "java/lang/Object";
  private static final String FUNCTION_CLASS = "java/util/function/Function";
  private static final String LOOKUP_CLASS = "java/lang/invoke/MethodHandles$Lookup";
  private static final String CONSTANTCALLSITE_CLASS = "java/lang/invoke/ConstantCallSite";
  private static final String LOOKUP_DESCRIPTOR = "L" + LOOKUP_CLASS + ";";
  private static final String BOOTSTRAP_DESCRIPTOR =
      "("
          + LOOKUP_DESCRIPTOR
          + "Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
  private static final Handle BOOTSTRAP_HANDLE =
      new Handle(H_INVOKESTATIC, DISPATCH_CLASS, "bootstrap", BOOTSTRAP_DESCRIPTOR, false);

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

  // argument slots shared by all static dispatch methods; VALUE_ARG may hold a mapping function
  private static final int KEY_ARG = 0;
  private static final int STORE_ID_ARG = 1;
  private static final int VALUE_ARG = 2;

  private static final String FUNCTION_APPLY_DESCRIPTOR =
      "(L" + OBJECT_CLASS + ";)L" + OBJECT_CLASS + ";";

  /** Emits only the invocation; argument loading and return instructions are shared. */
  @FunctionalInterface
  private interface Call {
    void emit(MethodVisitor mv, String method, String descriptor);
  }

  private static final Call GLOBAL_CALL =
      (mv, method, descriptor) ->
          mv.visitMethodInsn(INVOKESTATIC, GLOBAL_STORE_CLASS, method, descriptor, false);

  // Checked get/put share the terminal indy instructions in weakGet/weakPut.
  private static final Call WEAK_CALL =
      (mv, method, descriptor) -> {
        final String weakMethod = method.equals("get") ? "weakGet" : "weakPut";
        mv.visitMethodInsn(INVOKESTATIC, DISPATCH_CLASS, weakMethod, descriptor, false);
      };

  private static final Call INDY_CALL =
      (mv, method, descriptor) -> mv.visitInvokeDynamicInsn(method, descriptor, BOOTSTRAP_HANDLE);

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
    Path objectStoreGlue = javaPath.resolve("ObjectStoreGlue.java");

    // first generate dispatch glue for the field-inject package
    Path fieldInjectPackage = resourcePath.resolveSibling("fieldinject");
    Files.createDirectories(fieldInjectPackage);
    writeClassResource(fieldInjectPackage, KEY_CLASS, generateLocalKey());
    writeClassResource(fieldInjectPackage, KEY_CLASS + "$Detached", generateLocalDetachedKey());
    writeClassResource(fieldInjectPackage, DISPATCH_CLASS, generateLocalDispatch());

    // generate bootstrap dispatch glue that binds fallback calls via invokedynamic
    List<String> lines = new ArrayList<>();
    classHeader(lines, "ObjectStoreGlue");
    lines.add("  String GET_ACCESSOR = \"" + GET_ACCESSOR + "\";");
    lines.add("  String PUT_ACCESSOR = \"" + PUT_ACCESSOR + "\";");
    lines.add("  String GET_ACCESSOR_DESCRIPTOR = \"" + GET_ACCESSOR_DESCRIPTOR + "\";");
    lines.add("  String PUT_ACCESSOR_DESCRIPTOR = \"" + PUT_ACCESSOR_DESCRIPTOR + "\";");
    lines.add("  String FIELD_PREFIX = \"__datadogStore$\";");
    packGlue(lines, "KEY", BOOT_KEY_CLASS, generateBootKey());
    packGlue(lines, "DETACHED_KEY", BOOT_KEY_CLASS + "$Detached", generateBootDetachedKey());
    packGlue(lines, "DISPATCH", BOOT_DISPATCH_CLASS, generateBootDispatch());
    lines.add("}");
    Files.write(objectStoreGlue, lines, StandardCharsets.UTF_8);
  }

  private static Remapper bootRemapper() {
    Map<String, String> renames = new HashMap<>();
    renames.put(KEY_CLASS, BOOT_KEY_CLASS);
    renames.put(KEY_CLASS + "$Detached", BOOT_KEY_CLASS + "$Detached");
    renames.put(DISPATCH_CLASS, BOOT_DISPATCH_CLASS);
    return new SimpleRemapper(ASM9, renames);
  }

  /** Generates bytecode for the {@code KeyWithValue} marker interface. */
  static byte[] generateLocalKey() {
    ClassWriter cw = new ClassWriter(0);
    emitKey(cw);
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static byte[] generateBootKey() {
    ClassWriter cw = new ClassWriter(0);
    ClassVisitor cv = new ClassRemapper(cw, bootRemapper());
    emitKey(cv);
    cv.visitEnd();
    return cw.toByteArray();
  }

  private static void emitKey(ClassVisitor cv) {
    cv.visit(
        V1_8,
        ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT | ACC_SYNTHETIC,
        KEY_CLASS,
        null,
        OBJECT_CLASS,
        null);
    cv.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, GET_ACCESSOR, GET_ACCESSOR_DESCRIPTOR, null, null)
        .visitEnd();
    cv.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, PUT_ACCESSOR, PUT_ACCESSOR_DESCRIPTOR, null, null)
        .visitEnd();
  }

  static byte[] generateLocalDetachedKey() {
    ClassWriter cw = new ClassWriter(0);
    emitDetachedKey(cw);
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static byte[] generateBootDetachedKey() {
    ClassWriter cw = new ClassWriter(0);
    ClassVisitor cv = new ClassRemapper(cw, bootRemapper());
    emitDetachedKey(cv);
    cv.visitEnd();
    return cw.toByteArray();
  }

  private static void emitDetachedKey(ClassVisitor cv) {
    cv.visit(
        V1_8,
        ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT | ACC_SYNTHETIC,
        KEY_CLASS + "$Detached",
        null,
        OBJECT_CLASS,
        new String[] {KEY_CLASS});
  }

  /** Generates bytecode for {@code ObjectStoreDispatch}. */
  static byte[] generateLocalDispatch() {
    ClassWriter cw = new ClassWriter(COMPUTE_FRAMES);
    emitDispatch(cw, GLOBAL_CALL, GLOBAL_CALL);
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** Generates the bootstrap object-store dispatcher and its initialization methods. */
  private static byte[] generateBootDispatch() {
    ClassWriter cw = new ClassWriter(COMPUTE_FRAMES);
    ClassVisitor cv = new ClassRemapper(cw, bootRemapper());
    emitDispatch(cv, WEAK_CALL, INDY_CALL);
    emitBootstrap(cv);
    cv.visitEnd();
    return cw.toByteArray();
  }

  private static void emitDispatch(ClassVisitor cv, Call checkedCall, Call storeCall) {
    cv.visit(
        V1_8, ACC_PUBLIC | ACC_FINAL | ACC_SYNTHETIC, DISPATCH_CLASS, null, OBJECT_CLASS, null);

    // no constructor: this class is only ever used via its static dispatch methods

    // simple two-way dispatch: fast path calls the accessor directly, otherwise fall back
    emitChecked(cv, "get", GET_DESCRIPTOR, checkedCall);
    emitChecked(cv, "put", PUT_DESCRIPTOR, checkedCall);

    // double-checked get-then-put dispatch, shared by getOrPut/getOrCompute/remove
    emitDoubleChecked(
        cv, "getOrPut", GETORPUT_DESCRIPTOR, storeCall, mv -> mv.visitVarInsn(ALOAD, VALUE_ARG));
    emitDoubleChecked(
        cv,
        "getOrCompute",
        GETORCOMPUTE_DESCRIPTOR,
        storeCall,
        mv -> {
          mv.visitVarInsn(ALOAD, VALUE_ARG);
          mv.visitVarInsn(ALOAD, KEY_ARG);
          mv.visitMethodInsn(
              INVOKEINTERFACE, FUNCTION_CLASS, "apply", FUNCTION_APPLY_DESCRIPTOR, true);
        });
    emitDoubleChecked(cv, "remove", REMOVE_DESCRIPTOR, storeCall, mv -> mv.visitInsn(ACONST_NULL));

    // weakGet/weakPut skip the fast-path accessor and use the terminal store call
    emitForward(cv, "weakGet", "get", GET_DESCRIPTOR, storeCall);
    emitForward(cv, "weakPut", "put", PUT_DESCRIPTOR, storeCall);
  }

  /**
   * Emits bootstrap initialization and linkage.
   *
   * <p>Inject the glue, then initialize it with a lookup scoped to the {@code GlobalObjectStore}.
   * Wait for initialization to succeed before you redirect {@code ObjectStore} or call dispatch.
   *
   * <p>The first binding is permanent.
   */
  private static void emitBootstrap(ClassVisitor cv) {
    cv.visitField(
            ACC_PRIVATE | ACC_STATIC | ACC_VOLATILE, "globalLookup", LOOKUP_DESCRIPTOR, null, null)
        .visitEnd();
    cv.visitField(ACC_PRIVATE | ACC_STATIC, "linked", "Z", null, null).visitEnd();

    emitInitialize(cv);
    emitBootstrapMethod(cv);
  }

  /** Emits initialization that binds the global lookup and prelinks all fallback sites. */
  private static void emitInitialize(ClassVisitor cv) {
    MethodVisitor mv =
        cv.visitMethod(
            ACC_PUBLIC | ACC_STATIC | ACC_SYNCHRONIZED,
            "initialize",
            "(" + LOOKUP_DESCRIPTOR + ")V",
            null,
            null);

    // bytecode positions
    final Label lookupBound = new Label();
    final Label returnInitialized = new Label();

    // bytecode variables
    final int lookup = 0;
    final int key = 1;

    mv.visitCode();

    // use one lookup for every fallback so call sites cannot bind to different stores
    mv.visitFieldInsn(GETSTATIC, DISPATCH_CLASS, "globalLookup", LOOKUP_DESCRIPTOR);
    mv.visitJumpInsn(IFNONNULL, lookupBound);
    mv.visitVarInsn(ALOAD, lookup);
    mv.visitFieldInsn(PUTSTATIC, DISPATCH_CLASS, "globalLookup", LOOKUP_DESCRIPTOR);
    mv.visitLabel(lookupBound);

    mv.visitFieldInsn(GETSTATIC, DISPATCH_CLASS, "linked", "Z");
    mv.visitJumpInsn(IFNE, returnInitialized);

    // null writes leave the store untouched; prelink remove before getOrCompute
    // so its temporary entry can be removed without triggering further linkage
    mv.visitTypeInsn(NEW, OBJECT_CLASS);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false);
    mv.visitVarInsn(ASTORE, key);
    emitPrelinkCall(mv, key, "weakPut", PUT_DESCRIPTOR);
    emitPrelinkCall(mv, key, "weakGet", GET_DESCRIPTOR);
    emitPrelinkCall(mv, key, "getOrPut", GETORPUT_DESCRIPTOR);
    emitPrelinkCall(mv, key, "remove", REMOVE_DESCRIPTOR);
    emitPrelinkCall(mv, key, "getOrCompute", GETORCOMPUTE_DESCRIPTOR);
    // remove getOrCompute's temporary entry
    emitPrelinkCall(mv, key, "remove", REMOVE_DESCRIPTOR);

    // leave linked unset on failure so later calls fail again rather than report success
    mv.visitInsn(ICONST_1);
    mv.visitFieldInsn(PUTSTATIC, DISPATCH_CLASS, "linked", "Z");
    mv.visitLabel(returnInitialized);
    mv.visitInsn(RETURN);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** Emits the bootstrap method that binds a fallback to a constant call site. */
  private static void emitBootstrapMethod(ClassVisitor cv) {
    MethodVisitor mv =
        cv.visitMethod(ACC_PRIVATE | ACC_STATIC, "bootstrap", BOOTSTRAP_DESCRIPTOR, null, null);

    // bytecode variables
    final int methodName = 1;
    final int methodType = 2;

    mv.visitCode();

    // bind each fallback by name and type using the stored lookup
    mv.visitTypeInsn(NEW, CONSTANTCALLSITE_CLASS);
    mv.visitInsn(DUP);
    mv.visitFieldInsn(GETSTATIC, DISPATCH_CLASS, "globalLookup", LOOKUP_DESCRIPTOR);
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

  /** Calls a dispatch method on the temporary key to link its fallback instruction. */
  private static void emitPrelinkCall(MethodVisitor mv, int key, String method, String descriptor) {
    Type[] args = Type.getArgumentTypes(descriptor);
    mv.visitVarInsn(ALOAD, key);
    mv.visitInsn(ICONST_0);
    if (args.length > 2) {
      if (FUNCTION_CLASS.equals(args[2].getInternalName())) {
        mv.visitMethodInsn(
            INVOKESTATIC, FUNCTION_CLASS, "identity", "()Ljava/util/function/Function;", true);
      } else {
        mv.visitInsn(ACONST_NULL);
      }
    }
    mv.visitMethodInsn(INVOKESTATIC, DISPATCH_CLASS, method, descriptor, false);
    if (Type.getReturnType(descriptor).getSort() != Type.VOID) {
      mv.visitInsn(POP);
    }
  }

  /** Whether the descriptor takes a value or a mapping function after the key and store ID. */
  private static boolean hasValueArg(String descriptor) {
    return Type.getArgumentTypes(descriptor).length > 2;
  }

  /** Emits a method that unconditionally delegates through the supplied call strategy. */
  private static void emitForward(
      ClassVisitor cv, String method, String forwardMethod, String descriptor, Call call) {
    MethodVisitor mv = cv.visitMethod(ACC_PUBLIC | ACC_STATIC, method, descriptor, null, null);

    mv.visitCode();
    emitFallback(mv, call, forwardMethod, descriptor, 0);
    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** Emits a getter or putter that dispatches to the fast-path accessor or the fallback. */
  private static void emitChecked(ClassVisitor cv, String method, String descriptor, Call call) {
    final boolean hasValueArg = hasValueArg(descriptor);
    final int returnOpcode = Type.getReturnType(descriptor).getOpcode(IRETURN);
    final String accessorMethod = hasValueArg ? PUT_ACCESSOR : GET_ACCESSOR;
    final String accessorDescriptor =
        hasValueArg ? PUT_ACCESSOR_DESCRIPTOR : GET_ACCESSOR_DESCRIPTOR;

    MethodVisitor mv = cv.visitMethod(ACC_PUBLIC | ACC_STATIC, method, descriptor, null, null);

    // bytecode positions
    final Label fallback = new Label();

    mv.visitCode();
    emitInstanceOfCheck(mv, fallback);

    // fast path: ((KeyWithValue) key).accessorMethod(storeId[, value])
    mv.visitTypeInsn(CHECKCAST, KEY_CLASS);
    mv.visitVarInsn(ILOAD, STORE_ID_ARG);
    if (hasValueArg) {
      mv.visitVarInsn(ALOAD, VALUE_ARG);
    }
    mv.visitMethodInsn(INVOKEINTERFACE, KEY_CLASS, accessorMethod, accessorDescriptor, true);
    mv.visitInsn(returnOpcode);

    mv.visitLabel(fallback);
    emitFallback(mv, call, method, descriptor, 1);

    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /**
   * Emits the double-checked get/put dispatch shared by {@code getOrPut}, {@code getOrCompute} and
   * {@code remove}; {@code valueToStore} emits the value to put on the slow path.
   */
  private static void emitDoubleChecked(
      ClassVisitor cv,
      String method,
      String descriptor,
      Call call,
      Consumer<MethodVisitor> valueToStore) {

    final boolean hasValueArg = hasValueArg(descriptor);
    final int skipToReturnOpcode = hasValueArg ? IFNONNULL : IFNULL;

    MethodVisitor mv = cv.visitMethod(ACC_PUBLIC | ACC_STATIC, method, descriptor, null, null);

    // bytecode positions
    final Label fallback = new Label();
    final Label returnExisting = new Label();
    final Label skipPut = new Label();
    final Label monitorEntered = new Label();
    final Label monitorExited = new Label();
    final Label unlockAndRethrow = new Label();

    // bytecode variables
    final int accessor = hasValueArg ? VALUE_ARG + 1 : VALUE_ARG;
    final int existing = accessor + 1;
    // getOrPut/getOrCompute return the newly stored value; remove returns the previous value
    final int stored = hasValueArg ? existing : existing + 1;

    mv.visitCode();
    mv.visitTryCatchBlock(monitorEntered, monitorExited, unlockAndRethrow, null);

    emitInstanceOfCheck(mv, fallback);

    // KeyWithValue accessor = (KeyWithValue) key;
    mv.visitTypeInsn(CHECKCAST, KEY_CLASS);
    mv.visitVarInsn(ASTORE, accessor);

    // Object existing = accessor.$get$__dd_instrument$(storeId);
    emitAccessorGet(mv, accessor, existing);

    // if (existing [is/isn't] null) return existing;
    mv.visitVarInsn(ALOAD, existing);
    mv.visitJumpInsn(skipToReturnOpcode, returnExisting);

    // synchronized (accessor) {
    mv.visitVarInsn(ALOAD, accessor);
    mv.visitInsn(MONITORENTER);
    mv.visitLabel(monitorEntered);

    // existing = accessor.$get$__dd_instrument$(storeId); (recheck under the lock)
    emitAccessorGet(mv, accessor, existing);

    mv.visitVarInsn(ALOAD, existing);
    mv.visitJumpInsn(skipToReturnOpcode, skipPut);

    // stored = <valueToStore>; accessor.$put$__dd_instrument$(storeId, stored);
    valueToStore.accept(mv);
    mv.visitVarInsn(ASTORE, stored);
    mv.visitVarInsn(ALOAD, accessor);
    mv.visitVarInsn(ILOAD, STORE_ID_ARG);
    mv.visitVarInsn(ALOAD, stored);
    mv.visitMethodInsn(INVOKEINTERFACE, KEY_CLASS, PUT_ACCESSOR, PUT_ACCESSOR_DESCRIPTOR, true);

    mv.visitLabel(skipPut);
    mv.visitVarInsn(ALOAD, accessor);
    mv.visitInsn(MONITOREXIT);
    mv.visitLabel(monitorExited);
    mv.visitJumpInsn(GOTO, returnExisting);

    // } unlock and rethrow if anything above failed
    mv.visitLabel(unlockAndRethrow);
    mv.visitVarInsn(ALOAD, accessor);
    mv.visitInsn(MONITOREXIT);
    mv.visitInsn(ATHROW);

    mv.visitLabel(returnExisting);
    mv.visitVarInsn(ALOAD, existing);
    mv.visitInsn(ARETURN);

    mv.visitLabel(fallback);
    emitFallback(mv, call, method, descriptor, 1);

    mv.visitMaxs(-1, -1);
    mv.visitEnd();
  }

  /** Loads the remaining arguments, emits the selected call, and returns its result. */
  private static void emitFallback(
      MethodVisitor mv, Call call, String method, String descriptor, int loadedArguments) {
    Type[] arguments = Type.getArgumentTypes(descriptor);
    int local = 0;
    for (int i = 0; i < arguments.length; i++) {
      Type argument = arguments[i];
      if (i >= loadedArguments) {
        mv.visitVarInsn(argument.getOpcode(ILOAD), local);
      }
      local += argument.getSize();
    }
    call.emit(mv, method, descriptor);
    mv.visitInsn(Type.getReturnType(descriptor).getOpcode(IRETURN));
  }

  /**
   * Emits {@code if (!(key instanceof KeyWithValue)) goto notInjected;} leaving the key reference
   * on the stack, so callers don't need to reload the key.
   */
  private static void emitInstanceOfCheck(MethodVisitor mv, Label notInjected) {
    mv.visitVarInsn(ALOAD, KEY_ARG);
    mv.visitInsn(DUP);
    mv.visitTypeInsn(INSTANCEOF, KEY_CLASS);
    mv.visitJumpInsn(IFEQ, notInjected);
  }

  /** Emits {@code existing = accessor.$get$__dd_instrument$(storeId);} */
  private static void emitAccessorGet(MethodVisitor mv, int accessor, int existing) {
    mv.visitVarInsn(ALOAD, accessor);
    mv.visitVarInsn(ILOAD, STORE_ID_ARG);
    mv.visitMethodInsn(INVOKEINTERFACE, KEY_CLASS, GET_ACCESSOR, GET_ACCESSOR_DESCRIPTOR, true);
    mv.visitVarInsn(ASTORE, existing);
  }

  private static void packGlue(
      List<String> lines, String constantName, String internalName, byte[] bytecode) {
    lines.add("  /** Glue Id for " + constantName + " */");
    lines.add("  String " + constantName + "_ID = \"" + internalName.replace('/', '.') + "\";");
    lines.add("  /** Packed bytecode for " + constantName + " */");
    lines.add("  String " + constantName + " =");
    packBytecode(lines, bytecode);
  }

  /** Writes the given bytecode as a resource class file under the given package path. */
  private static void writeClassResource(Path packagePath, String internalName, byte[] bytecode)
      throws IOException {
    String simpleName = internalName.substring(internalName.lastIndexOf('/') + 1);
    Files.write(packagePath.resolve(simpleName + ".class"), bytecode);
  }
}
