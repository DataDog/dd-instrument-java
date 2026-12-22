package datadog.instrument.glue;

import static java.util.Arrays.asList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.ASM9;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.util.CheckClassAdapter;
import org.tabletest.junit.TableTest;

class ObjectStoreGlueGeneratorTest {

  @Test
  void keyBytecodeVerifies() {
    verifyAll(ObjectStoreGlueGenerator.generateLocalKey());
  }

  @Test
  void localDispatchVerifies() {
    verifyAll(ObjectStoreGlueGenerator.generateLocalDispatch());
  }

  @TableTest({
    "bootstrap",
    "false    ",
    "true     "
  })
  void fallbacksMatchStoreSignatures(boolean bootstrap) throws Exception {
    // GlobalObjectStore is package-private, so look it up by name
    Class<?> globalObjectStore = Class.forName("datadog.instrument.fieldinject.GlobalObjectStore");

    // collect every static call the generated dispatch makes to GlobalObjectStore
    String globalObjectStoreClass = Type.getInternalName(globalObjectStore);
    Set<String> fallbackCalls = new TreeSet<>();
    Set<String> dispatchMethods = new TreeSet<>();
    List<String> dynamicDispatchMethods = new ArrayList<>();
    new ClassReader(
            bootstrap
                ? Glue.unpackBytecode(ObjectStoreGlue.DISPATCH)
                : ObjectStoreGlueGenerator.generateLocalDispatch())
        .accept(
            new ClassVisitor(ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access,
                  String name,
                  String descriptor,
                  String signature,
                  String[] exceptions) {
                if ((access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC))
                    == (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) {
                  dispatchMethods.add(name + descriptor);
                }
                String dispatchMethod = name;
                return new MethodVisitor(ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode,
                      String owner,
                      String name,
                      String descriptor,
                      boolean isInterface) {
                    if (opcode == Opcodes.INVOKESTATIC && owner.equals(globalObjectStoreClass)) {
                      assertThat(bootstrap).isFalse();
                      fallbackCalls.add(name + descriptor);
                    }
                  }

                  @Override
                  public void visitInvokeDynamicInsn(
                      String name, String descriptor, Handle target, Object... arguments) {
                    assertThat(bootstrap).isTrue();
                    assertThat(target.getOwner())
                        .isEqualTo(ObjectStoreGlue.DISPATCH_ID.replace('.', '/'));
                    assertThat(target.getName()).isEqualTo("bootstrap");
                    dynamicDispatchMethods.add(dispatchMethod);
                    fallbackCalls.add(name + descriptor);
                  }
                };
              }
            },
            0);

    // the dispatch lives in the same package, so it can call any non-private static method
    Set<String> accessibleStaticMethods = new TreeSet<>();
    for (Method method : globalObjectStore.getDeclaredMethods()) {
      int modifiers = method.getModifiers();
      if (Modifier.isStatic(modifiers) && !Modifier.isPrivate(modifiers)) {
        accessibleStaticMethods.add(method.getName() + Type.getMethodDescriptor(method));
      }
    }

    Set<String> expectedFallbackCalls =
        new TreeSet<>(
            asList(
                "get(Ljava/lang/Object;I)Ljava/lang/Object;",
                "put(Ljava/lang/Object;ILjava/lang/Object;)V",
                "getOrPut(Ljava/lang/Object;ILjava/lang/Object;)Ljava/lang/Object;",
                "getOrCompute(Ljava/lang/Object;ILjava/util/function/Function;)Ljava/lang/Object;",
                "remove(Ljava/lang/Object;I)Ljava/lang/Object;"));
    Set<String> expectedDispatchMethods = new TreeSet<>(expectedFallbackCalls);
    expectedDispatchMethods.add("weakGet(Ljava/lang/Object;I)Ljava/lang/Object;");
    expectedDispatchMethods.add("weakPut(Ljava/lang/Object;ILjava/lang/Object;)V");
    if (bootstrap) {
      expectedDispatchMethods.add("initialize(Ljava/lang/invoke/MethodHandles$Lookup;)V");
    }

    assertThat(dispatchMethods).containsExactlyInAnyOrderElementsOf(expectedDispatchMethods);
    assertThat(fallbackCalls).containsExactlyInAnyOrderElementsOf(expectedFallbackCalls);
    assertThat(accessibleStaticMethods)
        .as("generated fallbacks must match non-private static methods on GlobalObjectStore")
        .containsAll(fallbackCalls);
    if (bootstrap) {
      assertThat(dynamicDispatchMethods)
          .as("get/put share the five indy instructions through weakGet/weakPut")
          .containsExactlyInAnyOrder("weakGet", "weakPut", "getOrPut", "getOrCompute", "remove");
    }
  }

  /** Perform strict class verification, like -Xverify:all */
  private static void verifyAll(byte[] bytecode) {
    StringWriter errors = new StringWriter();
    CheckClassAdapter.verify(new ClassReader(bytecode), false, new PrintWriter(errors));
    assertThat(errors.toString()).isEmpty();
  }

  @Test
  void bootstrapGlueVerifies() {
    List<byte[]> relocatedBytecode = relocatedBytecode();

    assertThat(relocatedBytecode)
        .extracting(bytecode -> new ClassReader(bytecode).getClassName().replace('/', '.'))
        .containsExactly(
            ObjectStoreGlue.KEY_ID, ObjectStoreGlue.DETACHED_KEY_ID, ObjectStoreGlue.DISPATCH_ID);

    // the relocated classes reference each other by their new java.lang names, which can't be
    // loaded via a normal class loader (the JVM forbids defining classes into java.* packages
    // outside the bootstrap loader), so we can't run full type-resolving verification here;
    // fall back to structural verification, which still catches corrupted/inconsistent bytecode
    for (byte[] bytecode : relocatedBytecode) {
      verifyStructure(bytecode);
      // relocated classes must live under the shared java.lang bootstrap namespace
      assertThat(new ClassReader(bytecode).getClassName()).startsWith("java/lang/$Datadog$");
    }
  }

  @Test
  void bootstrapGlueHasNoLocalTypeReferences() {
    // catches nested/helper classes missing from the relocation list, which would otherwise
    // only fail at runtime with NoClassDefFoundError when loaded from the bootstrap classpath
    Set<String> unrelocatedTypes = new TreeSet<>();
    Remapper collector =
        new Remapper(ASM9) {
          @Override
          public String map(String internalName) {
            if (internalName.startsWith("datadog/")) {
              unrelocatedTypes.add(internalName);
            }
            return internalName;
          }
        };
    for (byte[] bytecode : relocatedBytecode()) {
      new ClassReader(bytecode).accept(new ClassRemapper(new ClassWriter(0), collector), 0);
    }
    assertThat(unrelocatedTypes).isEmpty();
  }

  /** Unpacks the relocated bytecode from the build-time generated {@code ObjectStoreGlue}. */
  private static List<byte[]> relocatedBytecode() {
    return asList(
        Glue.unpackBytecode(ObjectStoreGlue.KEY),
        Glue.unpackBytecode(ObjectStoreGlue.DETACHED_KEY),
        Glue.unpackBytecode(ObjectStoreGlue.DISPATCH));
  }

  @Test
  void detachedMarkersExtendTheMatchingKeyWithoutMembers() {
    for (byte[] bytes :
        asList(
            ObjectStoreGlueGenerator.generateLocalDetachedKey(),
            Glue.unpackBytecode(ObjectStoreGlue.DETACHED_KEY))) {
      ClassReader reader = new ClassReader(bytes);
      String name = reader.getClassName();
      assertThat(name).endsWith("KeyWithValue$Detached");
      assertThat(reader.getInterfaces())
          .containsExactly(name.substring(0, name.length() - "$Detached".length()));
      org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
      reader.accept(node, 0);
      assertThat(node.fields).isEmpty();
      assertThat(node.methods).isEmpty();
      verifyStructure(bytes);
    }
  }

  /** Performs structural checks without resolving referenced types */
  private static void verifyStructure(byte[] bytecode) {
    new ClassReader(bytecode).accept(new CheckClassAdapter(new ClassWriter(0), true), 0);
  }
}
