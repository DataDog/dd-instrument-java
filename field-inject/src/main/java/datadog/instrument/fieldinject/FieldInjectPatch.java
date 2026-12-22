/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.ASM9;

import java.util.Arrays;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;

/** Applies an {@link InjectDecision} to a class-file. */
final class FieldInjectPatch {

  private final InjectableStores stores;
  private final String dispatchClass;
  private final String keyClass;
  private final String detachedClass;

  /**
   * @param stores the injectable stores
   * @param dispatchClass internal name of the selected dispatch class
   * @param keyClass internal name of the {@code KeyWithValue} copy matching the dispatch
   */
  FieldInjectPatch(InjectableStores stores, String dispatchClass, String keyClass) {
    this.stores = stores;
    this.dispatchClass = dispatchClass;
    this.keyClass = keyClass;
    this.detachedClass = keyClass + "$Detached";
  }

  /**
   * Injects the decided stores into the class-file.
   *
   * @param bytecode the class-file
   * @param expectedSuperName the superclass the decision assumed
   * @param expectedInterfaces the interfaces the decision assumed
   * @param decision the decision
   * @return the injected class-file; {@code null} to leave it unchanged
   */
  @Nullable
  byte[] inject(
      byte[] bytecode,
      @Nullable String expectedSuperName,
      @Nullable String[] expectedInterfaces,
      InjectDecision decision) {
    String marker = decision.detached ? detachedClass : keyClass;
    ClassReader cr = new ClassReader(bytecode);
    ClassWriter cw = new ClassWriter(cr, 0);
    cr.accept(
        new ClassVisitor(ASM9, cw) {
          @Override
          public void visit(
              int version,
              int access,
              String name,
              String signature,
              String superName,
              String[] interfaces) {
            String[] marked = Arrays.copyOf(interfaces, interfaces.length + 1);
            marked[interfaces.length] = marker;
            super.visit(version, access, name, signature, superName, marked);
          }
        },
        0);
    return cw.toByteArray();
  }
}
