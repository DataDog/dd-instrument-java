package datadog.instrument.classinject;

import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;

final class PreloadTestSupport {
  private PreloadTestSupport() {}

  static void enable() {
    ClassPreloader.enableClassPreloading(
        TestAgent.getInstrumentation(), RecordingListener.INSTANCE);
  }

  @SuppressFBWarnings(
      value = "DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED",
      justification = "Test fixtures deliberately use the caller's protection domain.")
  static Loader loader() {
    return new Loader();
  }

  static class Loader extends ClassLoader {
    Class<?> define(byte[] bytes) {
      return defineClass(null, bytes, 0, bytes.length);
    }

    Class<?> define(ByteBuffer bytes) {
      return defineClass(null, bytes, null);
    }
  }
}
