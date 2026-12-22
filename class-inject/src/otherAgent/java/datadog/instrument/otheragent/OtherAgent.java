/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.otheragent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Test-only agent whose transformer loads {@code otheragent.X} while transforming {@code A}. */
public final class OtherAgent {
  private OtherAgent() {}

  /**
   * Registers the nested-loading transformer.
   *
   * @param arguments unused
   * @param inst the instrumentation for this agent
   */
  public static void premain(String arguments, Instrumentation inst) {
    inst.addTransformer(
        new ClassFileTransformer() {
          @Override
          public byte[] transform(
              ClassLoader loader,
              String className,
              Class<?> classBeingRedefined,
              ProtectionDomain protectionDomain,
              byte[] bytecode) {
            if ("otheragent/A".equals(className)) {
              try {
                Class.forName("otheragent.X", false, loader);
              } catch (Throwable e) {
                System.setProperty("otheragent.failure", String.valueOf(e));
              }
            }
            return null;
          }
        });
  }
}
