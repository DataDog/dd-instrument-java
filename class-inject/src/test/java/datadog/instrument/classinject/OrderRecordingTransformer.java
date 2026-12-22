package datadog.instrument.classinject;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Records which classes are transformed, in order, and the definition context each one took. */
final class OrderRecordingTransformer implements ClassFileTransformer {
  private final Predicate<ClassLoader> loaderFilter;
  final List<String> order = Collections.synchronizedList(new ArrayList<>());
  final Map<String, ClassDefinitionContext> contexts = new ConcurrentHashMap<>();

  OrderRecordingTransformer(Predicate<ClassLoader> loaderFilter) {
    this.loaderFilter = loaderFilter;
  }

  @Override
  public byte[] transform(
      ClassLoader loader,
      String className,
      Class<?> classBeingRedefined,
      ProtectionDomain protectionDomain,
      byte[] bytecode) {
    if (classBeingRedefined == null && className != null && loaderFilter.test(loader)) {
      ClassDefinitionContext context = ClassDefinitionContext.take(loader, className);
      if (context != null) {
        contexts.put(className, context);
      }
      order.add(className);
    }
    return null;
  }

  /** Asserts each class was transformed exactly once, after its in-family parents. */
  void assertParentsFirst(Map<String, List<String>> parents, Iterable<String> loaded) {
    List<String> seen;
    synchronized (order) {
      seen = new ArrayList<>(order);
    }
    Map<String, Integer> position = new HashMap<>();
    for (int i = 0; i < seen.size(); i++) {
      assertThat(position.put(seen.get(i), i)).as("transformed twice: " + seen.get(i)).isNull();
    }
    for (String name : loaded) {
      assertThat(position).as("never transformed").containsKey(name);
      for (String parent : parents.get(name)) {
        assertThat(position.get(parent))
            .as(parent + " transformed before " + name)
            .isNotNull()
            .isLessThan(position.get(name));
      }
    }
  }
}
