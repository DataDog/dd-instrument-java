package datadog.instrument.classinject.otheragent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** A second JPLIS agent, with no production dependencies. */
public final class OtherAgent {
  private static volatile Runnable callback;

  private OtherAgent() {}

  public static void setCallback(Runnable next) {
    callback = next;
  }

  public static void premain(String arguments, Instrumentation inst) {
    inst.addTransformer(
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader loader,
              String name,
              Class<?> redefined,
              ProtectionDomain domain,
              byte[] bytes) {
            Runnable current = callback;
            if ("otheragent/Outer".equals(name) && current != null) {
              current.run();
            }
            return null;
          }
        });
  }
}
