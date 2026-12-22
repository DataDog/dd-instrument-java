package datadog.instrument.classinject;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.glue.DefineHookGlue;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // test loaders
class DefineHookGlueTest {

  private static Method beforeDefineBytes;
  private static Method beforeDefineBuffer;

  @BeforeAll
  static void injectAndInitializeHook() throws Exception {
    ClassInjector.enableClassInjection(TestAgent.getInstrumentation());
    Class<?> hook =
        ClassInjector.injectBootClass(
            DefineHookGlue.HOOK_ID, DefineHookGlue.HOOK.getBytes(ISO_8859_1));
    assertThat(hook.getClassLoader()).isNull();
    hook.getMethod("initialize", MethodHandles.Lookup.class)
        .invoke(null, MethodHandles.lookup().in(RecordingTarget.class));
    beforeDefineBytes =
        hook.getMethod("beforeDefine", ClassLoader.class, byte[].class, int.class, int.class);
    beforeDefineBuffer = hook.getMethod("beforeDefine", ClassLoader.class, ByteBuffer.class);
  }

  @AfterEach
  void reset() {
    RecordingTarget.calls.clear();
    RecordingTarget.throwing.set(false);
  }

  @Test
  void injectedHookForwardsToInitializedTarget() throws Exception {
    ClassLoader loader = new ClassLoader(null) {};
    byte[] bytes = {1, 2, 3, 4, 5};

    beforeDefineBytes.invoke(null, loader, bytes, 1, 3);
    assertThat(RecordingTarget.calls).hasSize(1);
    Call call = RecordingTarget.calls.get(0);
    assertThat(call.loader).isSameAs(loader);
    assertThat(call.bytes).isSameAs(bytes);
    assertThat(call.offset).isEqualTo(1);
    assertThat(call.length).isEqualTo(3);

    // heap buffers are forwarded by the JDK to the byte[] overload, so the hook ignores them
    RecordingTarget.calls.clear();
    beforeDefineBuffer.invoke(null, loader, ByteBuffer.wrap(bytes));
    assertThat(RecordingTarget.calls).isEmpty();

    // direct buffers are copied from their position to their limit, leaving the buffer unchanged
    ByteBuffer direct = ByteBuffer.allocateDirect(8);
    direct.put(new byte[] {9, 9, 6, 7, 8, 9, 9, 9});
    ((Buffer) direct).position(2).limit(5); // Buffer: avoid covariant 9+ overloads on 8
    beforeDefineBuffer.invoke(null, loader, direct);
    assertThat(direct.position()).isEqualTo(2);
    assertThat(direct.limit()).isEqualTo(5);
    assertThat(RecordingTarget.calls).hasSize(1);
    call = RecordingTarget.calls.get(0);
    assertThat(call.loader).isSameAs(loader);
    assertThat(copyOf(call)).containsExactly(6, 7, 8);
  }

  @Test
  void bridgeSwallowsFailures() throws Exception {
    ClassLoader loader = new ClassLoader(null) {};
    RecordingTarget.throwing.set(true);

    // the bound target throws: nothing escapes either overload
    beforeDefineBytes.invoke(null, loader, new byte[] {1, 2, 3}, 0, 3);
    ByteBuffer direct = ByteBuffer.allocateDirect(3);
    beforeDefineBuffer.invoke(null, loader, direct);
    assertThat(RecordingTarget.calls).hasSize(2);

    // failures while handling the buffer itself are swallowed by the same handler
    RecordingTarget.throwing.set(false);
    RecordingTarget.calls.clear();
    beforeDefineBuffer.invoke(null, loader, null);
    assertThat(RecordingTarget.calls).isEmpty();
  }

  private static byte[] copyOf(Call call) {
    byte[] copy = new byte[call.length];
    System.arraycopy(call.bytes, call.offset, copy, 0, call.length);
    return copy;
  }

  static final class Call {
    final ClassLoader loader;
    final byte[] bytes;
    final int offset;
    final int length;

    Call(ClassLoader loader, byte[] bytes, int offset, int length) {
      this.loader = loader;
      this.bytes = bytes;
      this.offset = offset;
      this.length = length;
    }
  }

  static final class RecordingTarget {
    static final List<Call> calls = new CopyOnWriteArrayList<>();
    static final AtomicBoolean throwing = new AtomicBoolean();

    static void beforeDefine(ClassLoader loader, byte[] bytes, int offset, int length) {
      if (loader == null) {
        return; // ignore the bridge's own linkage call
      }
      calls.add(new Call(loader, bytes, offset, length));
      if (throwing.get()) {
        throw new IllegalStateException("target failure");
      }
    }
  }
}
