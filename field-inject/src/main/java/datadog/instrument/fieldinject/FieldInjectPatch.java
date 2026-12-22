/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2026-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import java.util.Arrays;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * Rewrites decided classes; the decision and registry are fixed when instrumentation is enabled.
 */
final class FieldInjectPatch {
  final InjectableStores stores;
  final String dispatchClass;
  final String keyClass;

  FieldInjectPatch(InjectableStores stores, String dispatchClass, String keyClass) {
    this.stores = stores;
    this.dispatchClass = dispatchClass;
    this.keyClass = keyClass;
  }

  @Nullable
  byte[] inject(
      byte[] bytecode,
      @Nullable String expectedSuperName,
      @Nullable String[] expectedInterfaces,
      InjectDecision decision) {
    ClassReader reader = new ClassReader(bytecode);
    ClassWriter writer = new ClassWriter(reader, 0);
    reader.accept(
        new ClassVisitor(Opcodes.ASM9, writer) {
          @Override
          public void visit(
              int version,
              int access,
              String name,
              String signature,
              String parent,
              String[] interfaces) {
            String[] marked = Arrays.copyOf(interfaces, interfaces.length + 1);
            marked[interfaces.length] = decision.detached ? keyClass + "$Detached" : keyClass;
            super.visit(version, access, name, signature, parent, marked);
          }
        },
        0);
    return writer.toByteArray();
  }
}
