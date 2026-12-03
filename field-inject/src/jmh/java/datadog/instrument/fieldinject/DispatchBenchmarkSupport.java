/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.*;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.testing.TestAgent;
import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SimpleRemapper;

final class DispatchBenchmarkSupport {
  private static final String BOOT_PREFIX = "java/lang/$Datadog$";
  private static final String DIRECT_DISPATCH = BOOT_PREFIX + "ObjectStoreDispatch";
  private static final String BOOT_GLOBAL_STORE = BOOT_PREFIX + "GlobalObjectStore";
  private static final String BRIDGE = BOOT_PREFIX + "DispatchBenchmarkBridge";
  private static final String LOCAL_GLOBAL_STORE =
      "datadog/instrument/fieldinject/GlobalObjectStore";
  private static byte[] directDispatcher;
  private static String installed;

  private DispatchBenchmarkSupport() {}

  static synchronized void install(String variant) throws Exception {
    if (installed != null) {
      if (!installed.equals(variant)) {
        throw new IllegalStateException("Use a separate JMH fork for each variant");
      }
      return;
    }
    Instrumentation inst = TestAgent.getInstrumentation();
    ClassInjector.enableClassInjection(inst);
    injectDirectStore();
    String dispatchClass = DIRECT_DISPATCH;
    if (!variant.equals("direct")) {
      Class<?> bridge = ClassInjector.injectBootClass(BRIDGE.replace('/', '.'), relocateBridge());
      Map<String, MethodHandle> targets = new HashMap<>();
      MethodHandles.Lookup lookup = MethodHandles.lookup();
      for (Method method : GlobalObjectStore.class.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers())) {
          targets.put(method.getName(), lookup.unreflect(method));
        }
      }
      bridge.getMethod("initialize", Map.class).invoke(null, targets);
      dispatchClass = BOOT_PREFIX + "ObjectStoreDispatch_" + variant;
      ClassInjector.injectBootClass(
          dispatchClass.replace('/', '.'), dispatcher(variant, dispatchClass));
    }
    inst.addTransformer(new SelectDispatch(dispatchClass), true);
    inst.retransformClasses(ObjectStore.class);
    installed = variant;
  }

  // Keep the measured baseline independent of the production bootstrap dispatcher.
  private static void injectDirectStore() throws Exception {
    List<Class<?>> classes =
        new ArrayList<>(Arrays.asList(GlobalObjectStore.class.getDeclaredClasses()));
    classes.add(GlobalObjectStore.class);
    classes.add(Class.forName("datadog.instrument.fieldinject.KeyWithValue"));
    classes.add(Class.forName("datadog.instrument.fieldinject.ObjectStoreDispatch"));
    Map<String, String> renames = new HashMap<>();
    for (Class<?> type : classes) {
      String name = Type.getInternalName(type);
      renames.put(name, BOOT_PREFIX + name.substring(name.lastIndexOf('/') + 1));
    }
    Remapper remapper = new SimpleRemapper(ASM9, renames);
    Map<String, byte[]> bytecode = new LinkedHashMap<>();
    for (Class<?> type : classes) {
      ClassWriter writer = new ClassWriter(0);
      new ClassReader(type.getName())
          .accept(new ClassRemapper(writer, remapper), ClassReader.SKIP_DEBUG);
      bytecode.put(renames.get(Type.getInternalName(type)).replace('/', '.'), writer.toByteArray());
    }
    directDispatcher = bytecode.get(DIRECT_DISPATCH.replace('/', '.'));
    ClassInjector.injectBootClasses(bytecode);
  }

  private static byte[] relocateBridge() throws IOException {
    ClassWriter writer = new ClassWriter(0);
    new ClassReader(DispatchBridge.class.getName())
        .accept(
            new ClassRemapper(
                writer,
                new SimpleRemapper(ASM9, Type.getInternalName(DispatchBridge.class), BRIDGE)),
            0);
    return writer.toByteArray();
  }

  private static byte[] dispatcher(String variant, String dispatchClass) throws IOException {
    ClassWriter writer = new ClassWriter(0);
    Handle bootstrap =
        new Handle(
            H_INVOKESTATIC,
            BRIDGE,
            "bootstrap",
            MethodType.methodType(
                    java.lang.invoke.CallSite.class,
                    MethodHandles.Lookup.class,
                    String.class,
                    MethodType.class)
                .toMethodDescriptorString(),
            false);
    new ClassReader(directDispatcher)
        .accept(
            new ClassRemapper(
                new ClassVisitor(ASM9, writer) {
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
                        if (opcode == INVOKESTATIC && BOOT_GLOBAL_STORE.equals(owner)) {
                          if (variant.equals("indy")) {
                            visitInvokeDynamicInsn(name, descriptor, bootstrap);
                          } else {
                            super.visitMethodInsn(
                                INVOKESTATIC, dispatchClass, "fallback$" + name, descriptor, false);
                          }
                        } else {
                          super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                        }
                      }
                    };
                  }

                  @Override
                  public void visitEnd() {}
                },
                new SimpleRemapper(ASM9, DIRECT_DISPATCH, dispatchClass)),
            0);
    if (variant.equals("finalHandle")) {
      String template = Type.getInternalName(FinalHandleFallback.class);
      Map<String, String> renames = new HashMap<>();
      renames.put(template, dispatchClass);
      renames.put(Type.getInternalName(DispatchBridge.class), BRIDGE);
      Remapper remapper =
          new SimpleRemapper(ASM9, renames) {
            @Override
            public String mapMethodName(String owner, String name, String descriptor) {
              return owner.equals(template) && !name.startsWith("<")
                  ? "fallback$" + name
                  : super.mapMethodName(owner, name, descriptor);
            }
          };
      new ClassReader(FinalHandleFallback.class.getName())
          .accept(
              new ClassRemapper(
                  new ClassVisitor(ASM9, writer) {
                    @Override
                    public void visit(
                        int version,
                        int access,
                        String name,
                        String signature,
                        String superName,
                        String[] interfaces) {}

                    @Override
                    public MethodVisitor visitMethod(
                        int access,
                        String name,
                        String descriptor,
                        String signature,
                        String[] exceptions) {
                      return name.equals("<init>")
                          ? null
                          : super.visitMethod(access, name, descriptor, signature, exceptions);
                    }

                    @Override
                    public void visitEnd() {}
                  },
                  remapper),
              0);
    } else if (!variant.equals("indy")) {
      throw new IllegalArgumentException(variant);
    }
    writer.visitEnd();
    return writer.toByteArray();
  }

  private static final class SelectDispatch implements ClassFileTransformer {
    private final String dispatchClass;

    SelectDispatch(String dispatchClass) {
      this.dispatchClass = dispatchClass;
    }

    @Override
    @Nullable
    public byte[] transform(
        @Nullable ClassLoader loader,
        @Nullable String className,
        @Nullable Class<?> redefined,
        @Nullable ProtectionDomain domain,
        byte[] bytecode) {
      if (redefined == null || !"datadog/instrument/fieldinject/ObjectStore".equals(className)) {
        return null;
      }
      ClassReader reader = new ClassReader(bytecode);
      ClassWriter writer = new ClassWriter(reader, 0);
      reader.accept(
          new ClassRemapper(writer, new SimpleRemapper(ASM9, LOCAL_GLOBAL_STORE, dispatchClass)),
          0);
      return writer.toByteArray();
    }
  }
}
