package datadog.instrument.fieldinject;

import static org.objectweb.asm.Opcodes.ASM9;

import datadog.instrument.classinject.ClassDefinitionContext;
import datadog.instrument.classmatch.ClassFile;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;

/**
 * Routes initial defines like the field-injection transformer, but only adds the marker interface.
 * Records each decision so tests can compare replay against what was decided at transform time.
 */
final class StubMarkerTransformer implements ClassFileTransformer {

  /** How a class was decided. */
  enum Route {
    COMPLETE,
    INCOMPLETE,
    NO_CONTEXT
  }

  /** What the transformer saw and decided for one definition attempt. */
  static final class Decided {
    final Route route;
    @Nullable final InjectDecision decision;

    Decided(Route route, @Nullable InjectDecision decision) {
      this.route = route;
      this.decision = decision;
    }
  }

  private final FieldInjectDecider decider;
  private final String prefix;

  final Map<String, List<Decided>> decided = new ConcurrentHashMap<>();
  final List<Throwable> failures = new CopyOnWriteArrayList<>();

  /** Runs while the named class is being transformed (i.e. inside this agent's callback). */
  final Map<String, Runnable> duringTransform = new ConcurrentHashMap<>();

  StubMarkerTransformer(FieldInjectDecider decider, String prefix) {
    this.decider = decider;
    this.prefix = prefix;
  }

  @Override
  @Nullable
  public byte[] transform(
      @Nullable ClassLoader loader,
      @Nullable String className,
      @Nullable Class<?> classBeingRedefined,
      @Nullable ProtectionDomain protectionDomain,
      byte[] bytecode) {
    if (classBeingRedefined != null || className == null || !className.startsWith(prefix)) {
      return null;
    }
    try {
      Runnable callback = duringTransform.get(className);
      if (callback != null) {
        callback.run();
      }
      ClassDefinitionContext context = ClassDefinitionContext.take(loader, className);
      Route route;
      InjectDecision decision;
      if (context != null && context.complete()) {
        route = Route.COMPLETE;
        decision = (InjectDecision) context.payload();
      } else {
        route = context != null ? Route.INCOMPLETE : Route.NO_CONTEXT;
        decision = decider.decideIncomplete(loader, ClassFile.header(bytecode));
      }
      decided
          .computeIfAbsent(className, k -> new CopyOnWriteArrayList<>())
          .add(new Decided(route, decision));
      if (decision == null) {
        return null;
      }
      String marker = decision.detached ? decider.detachedClass : decider.keyClass;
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
    } catch (Throwable e) {
      failures.add(e);
      return null;
    }
  }

  /** The last decision made for the class; {@code null} if none was recorded. */
  @Nullable
  Decided last(String internalName) {
    List<Decided> list = decided.get(internalName);
    return list == null || list.isEmpty() ? null : list.get(list.size() - 1);
  }
}
