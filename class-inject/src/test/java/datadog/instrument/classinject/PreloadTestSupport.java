package datadog.instrument.classinject;

import datadog.instrument.testing.TestAgent;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import org.objectweb.asm.ClassReader;

/** Sets up preloading once per JVM with the shared {@link RecordingListener}. */
final class PreloadTestSupport {
  private static boolean enabled;

  private PreloadTestSupport() {}

  static synchronized void enable() {
    if (!enabled) {
      // load the listener's own classes first, so recording never re-enters itself
      RecordingListener.INSTANCE.beforeDefine(null, 0, "warmup", null, new Class<?>[0]);
      RecordingListener.INSTANCE.reset();
      ClassPreloader.enableClassPreloading(
          TestAgent.getInstrumentation(), RecordingListener.INSTANCE);
      enabled = true;
    }
  }

  /** Copies the bytes into a direct buffer, ready to read. */
  static ByteBuffer directBuffer(byte[] bytes) {
    ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length);
    direct.put(bytes);
    ((Buffer) direct).flip(); // Buffer: avoid covariant 9+ overloads on 8
    return direct;
  }

  /** Fresh loader that can define classes from byte arrays and buffers. */
  static final class TestLoader extends ClassLoader {
    TestLoader() {
      super(TestLoader.class.getClassLoader());
    }

    TestLoader(ClassLoader parent) {
      super(parent);
    }

    Class<?> define(byte[] bytes) {
      return define(bytes, 0, bytes.length);
    }

    Class<?> defineNamed(String name, byte[] bytes) {
      return defineClass(name, bytes, 0, bytes.length, null);
    }

    Class<?> define(byte[] bytes, int offset, int length) {
      String name = new ClassReader(bytes, offset, length).getClassName().replace('/', '.');
      return defineClass(name, bytes, offset, length, null);
    }

    Class<?> define(ByteBuffer buffer) {
      byte[] bytes = new byte[buffer.remaining()];
      buffer.duplicate().get(bytes);
      String name = new ClassReader(bytes).getClassName().replace('/', '.');
      return defineClass(name, buffer, null);
    }
  }
}
