/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache-2.0 License.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2025-Present Datadog, Inc.
 */

package datadog.instrument.fieldinject;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * Injects store fields into classes as they are defined. Registered non-retransformable, so
 * retransforms keep the injected layout without calling it; only {@code redefineClasses} calls it
 * again, with new bytes that need the same layout.
 */
final class FieldInjectTransformer implements ClassFileTransformer {

  private final FieldInjectDecider decider;
  private final FieldInjectPatch patch;

  FieldInjectTransformer(FieldInjectDecider decider, FieldInjectPatch patch) {
    this.decider = decider;
    this.patch = patch;
  }

  @Override
  @Nullable
  public byte[] transform(
      @Nullable ClassLoader loader,
      @Nullable String className,
      @Nullable Class<?> classBeingRedefined,
      @Nullable ProtectionDomain protectionDomain,
      byte[] bytecode) {
    if (className == null) {
      return null; // VM-anonymous classes on 8 (lambdas, LambdaForms)
    }
    try {
      if (classBeingRedefined != null) {
        return redefine(loader, classBeingRedefined, bytecode);
      }
      ClassDefinitionContext context = ClassDefinitionContext.take(loader, className);
      if (context != null && context.complete()) {
        // decided in the hook, with every parent loaded
        InjectDecision decision = (InjectDecision) context.payload();
        if (decision == null) {
          return null;
        }
        return patch.inject(bytecode, context.superName(), context.interfaces(), decision);
      }
      // no context, or a failed preload: decide from class-files (nothing to verify against)
      InjectDecision decision = decider.decideIncomplete(loader, ClassFile.header(bytecode));
      if (decision == null) {
        return null;
      }
      return patch.inject(bytecode, null, null, decision);
    } catch (Throwable e) {
      return null;
    }
  }

  /** Re-decides from the redefine's input bytes, so the class keeps the layout it was given. */
  @Nullable
  private byte[] redefine(
      @Nullable ClassLoader loader, Class<?> classBeingRedefined, byte[] bytecode) {
    ClassHeader header = ClassFile.header(bytecode);
    for (String iface : header.interfaces) {
      if (iface.equals(decider.keyClass) || iface.equals(decider.detachedClass)) {
        return null; // input already injected; never add duplicates
      }
    }
    // verify the superclass only: later transformers may have added interfaces to the class
    Class<?> superClass = classBeingRedefined.getSuperclass();
    String expectedSuperName = superClass != null ? superClass.getName().replace('.', '/') : null;
    boolean marked = false;
    for (Class<?> iface : classBeingRedefined.getInterfaces()) {
      String name = iface.getName();
      if (name.equals(decider.detachedClassName)) {
        InjectDecision decision = decider.decideIncomplete(loader, header);
        return decision != null ? patch.inject(bytecode, expectedSuperName, null, decision) : null;
      }
      if (name.equals(decider.keyClassName)) {
        marked = true;
      }
    }
    if (!marked) {
      return null;
    }
    // only the interfaces the input lists; ones added by later transformers are left out
    Class<?>[] interfaces = classBeingRedefined.getInterfaces();
    Class<?>[] listed = new Class<?>[interfaces.length];
    int count = 0;
    for (Class<?> iface : interfaces) {
      String internalName = iface.getName().replace('.', '/');
      for (String headerIface : header.interfaces) {
        if (headerIface.equals(internalName)) {
          listed[count++] = iface;
          break;
        }
      }
    }
    InjectDecision decision =
        decider.decision(
            loader, header.access, header.className, superClass, Arrays.copyOf(listed, count));
    return decision != null ? patch.inject(bytecode, expectedSuperName, null, decision) : null;
  }
}
