package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.ASM9;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classmatch.ClassFile;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;

/** Records transform-time decisions independently of the decider's subsequent marker replay. */
final class StubMarkerTransformer implements ClassFileTransformer {
  private final FieldInjectDecider decider;
  private final Map<ClassLoader, Map<String, InjectDecision>> decisions = new IdentityHashMap<>();

  StubMarkerTransformer(FieldInjectDecider decider) {
    this.decider = decider;
  }

  InjectDecision decision(Class<?> type) {
    return decision(type.getClassLoader(), type.getName().replace('.', '/'));
  }

  InjectDecision decision(ClassLoader loader, String name) {
    Map<String, InjectDecision> byName = decisions.get(loader);
    return byName == null ? null : byName.get(name);
  }

  @Override
  public byte[] transform(
      ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
    if (name == null || redefined != null) {
      return null;
    }
    ClassDefinitionContext context = ClassDefinitionContext.take(loader, name);
    if (!name.startsWith("decision/")) {
      return null;
    }
    InjectDecision decision =
        context != null && context.complete()
            ? (InjectDecision) context.payload()
            : decider.decideIncomplete(loader, ClassFile.header(bytes));
    if (decision == null) {
      return null;
    }
    Map<String, InjectDecision> byName = decisions.get(loader);
    if (byName == null) {
      byName = new HashMap<>();
      decisions.put(loader, byName);
    }
    byName.put(name, decision);
    return mark(bytes, decision.detached ? decider.detachedKeyClass : decider.keyClass);
  }

  static byte[] mark(byte[] bytes, String marker) {
    ClassReader reader = new ClassReader(bytes);
    ClassWriter writer = new ClassWriter(reader, 0);
    reader.accept(
        new ClassVisitor(ASM9, writer) {
          @Override
          public void visit(
              int version,
              int access,
              String name,
              String signature,
              String parent,
              String[] interfaces) {
            String[] marked = Arrays.copyOf(interfaces, interfaces.length + 1);
            marked[interfaces.length] = marker;
            super.visit(version, access, name, signature, parent, marked);
          }
        },
        0);
    return writer.toByteArray();
  }
}
