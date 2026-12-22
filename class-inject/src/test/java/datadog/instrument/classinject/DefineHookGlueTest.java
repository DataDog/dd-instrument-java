package datadog.instrument.classinject;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.glue.DefineHookGlue;
import datadog.instrument.testing.TestAgent;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Collections;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;

class DefineHookGlueTest {
  private static Method byteArrayHook;
  private static Method bufferHook;

  @BeforeAll
  static void initialize() throws Exception {
    ClassInjector.enableClassInjection(TestAgent.getInstrumentation());
    ClassInjector.injectBootClasses(
        Collections.singletonMap(DefineHookGlue.HOOK_ID, DefineHookGlue.HOOK.getBytes(ISO_8859_1)));
    Class<?> hook = Class.forName(DefineHookGlue.HOOK_ID, false, null);
    hook.getMethod("initialize", MethodHandles.Lookup.class)
        .invoke(null, MethodHandles.lookup().in(RecordingTarget.class));
    // A subsequent caller must not replace the binding.
    hook.getMethod("initialize", MethodHandles.Lookup.class).invoke(null, MethodHandles.lookup());
    byteArrayHook =
        hook.getMethod("beforeDefine", ClassLoader.class, byte[].class, int.class, int.class);
    bufferHook = hook.getMethod("beforeDefine", ClassLoader.class, ByteBuffer.class);
  }

  @BeforeEach
  void reset() {
    RecordingTarget.reset();
  }

  @Test
  void injectedHookForwardsToInitializedTarget() throws Exception {
    ClassLoader loader = getClass().getClassLoader();
    byte[] bytes = {9, 1, 2, 3, 8};
    byteArrayHook.invoke(null, loader, bytes, 1, 3);
    assertThat(RecordingTarget.calls).isEqualTo(1);
    assertThat(RecordingTarget.loader).isSameAs(loader);
    assertThat(RecordingTarget.bytes).isSameAs(bytes);
    assertThat(RecordingTarget.offset).isEqualTo(1);
    assertThat(RecordingTarget.length).isEqualTo(3);

    bufferHook.invoke(null, loader, ByteBuffer.wrap(bytes));
    assertThat(RecordingTarget.calls).isEqualTo(1);

    ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length);
    direct.put(bytes);
    Buffer cursor = direct;
    cursor.position(1);
    cursor.limit(4);
    cursor.mark();
    bufferHook.invoke(null, loader, direct.asReadOnlyBuffer());
    assertThat(RecordingTarget.calls).isEqualTo(2);
    assertThat(RecordingTarget.loader).isSameAs(loader);
    assertThat(RecordingTarget.bytes).containsExactly(1, 2, 3);
    assertThat(RecordingTarget.offset).isZero();
    assertThat(RecordingTarget.length).isEqualTo(3);
    assertThat(direct.position()).isEqualTo(1);
    assertThat(direct.limit()).isEqualTo(4);
    cursor.reset();
  }

  @Test
  void bridgeSwallowsFailures() throws Exception {
    RecordingTarget.throwOnCall();
    byteArrayHook.invoke(null, null, new byte[0], 0, 0);
    bufferHook.invoke(null, null, ByteBuffer.allocateDirect(3));
    assertThat(RecordingTarget.calls).isEqualTo(2);
    // Even a failure before reaching the observer is contained by the buffer bridge.
    bufferHook.invoke(null, null, null);
    assertThat(RecordingTarget.calls).isEqualTo(2);
  }

  @Test
  void entireBridgeBodyIsProtected() {
    ClassNode hook = new ClassNode();
    new ClassReader(DefineHookGlue.HOOK.getBytes(ISO_8859_1)).accept(hook, 0);
    int overloads = 0;
    for (MethodNode method : hook.methods) {
      if (!method.name.equals("beforeDefine")) {
        continue;
      }
      overloads++;
      assertThat(method.tryCatchBlocks).hasSize(1);
      TryCatchBlockNode handler = method.tryCatchBlocks.get(0);
      assertThat(handler.type).isEqualTo("java/lang/Throwable");
      int start = method.instructions.indexOf(handler.start);
      int end = method.instructions.indexOf(handler.end);
      for (AbstractInsnNode instruction : method.instructions) {
        int opcode = instruction.getOpcode();
        if (opcode == Opcodes.INVOKEVIRTUAL
            || opcode == Opcodes.INVOKEDYNAMIC
            || opcode == Opcodes.NEWARRAY) {
          assertThat(method.instructions.indexOf(instruction)).isBetween(start + 1, end - 1);
        }
      }
    }
    assertThat(overloads).isEqualTo(2);
  }

  static final class RecordingTarget {
    static int calls;
    static boolean fail;
    static ClassLoader loader;
    static byte[] bytes;
    static int offset;
    static int length;

    static void reset() {
      calls = 0;
      fail = false;
      bytes = null;
      loader = null;
    }

    static void throwOnCall() {
      fail = true;
    }

    static void beforeDefine(ClassLoader definingLoader, byte[] bytecode, int start, int size) {
      calls++;
      if (fail) {
        throw new AssertionError("observer failure");
      }
      loader = definingLoader;
      bytes = bytecode;
      offset = start;
      length = size;
    }
  }
}
