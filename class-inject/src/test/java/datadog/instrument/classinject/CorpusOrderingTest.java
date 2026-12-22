package datadog.instrument.classinject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.instrument.classmatch.ClassHeader;
import datadog.instrument.testing.ClassLoadingCorpus;
import datadog.instrument.testing.TestAgent;
import datadog.instrument.utils.JVM;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CorpusOrderingTest {
  @BeforeAll
  static void enable() {
    PreloadTestSupport.enable();
  }

  @Test
  void everyCorpusClassTransformedAfterItsParents() throws Exception {
    assumeTrue(JVM.atLeastJava(17));
    ClassLoadingCorpus corpus = ClassLoadingCorpus.read();
    try (URLClassLoader loader = corpus.newLoader()) {
      OrderRecordingTransformer observer = new OrderRecordingTransformer(loader);
      TestAgent.getInstrumentation().addTransformer(observer);
      try {
        Set<String> loaded = new HashSet<>();
        for (String name : corpus.names) {
          try {
            Class.forName(name, false, loader);
            loaded.add(name.replace('.', '/'));
          } catch (ClassNotFoundException | LinkageError expected) {
            // Some optional integrations reference dependencies outside the runtime closure.
          }
        }
        assertThat(loaded.size()).isGreaterThan(9000);
        Set<String> transformed = new HashSet<>();
        List<ClassHeader> successful = new ArrayList<>();
        for (ClassHeader header : observer.order) {
          transformed.add(header.className);
          if (loaded.contains(header.className)) {
            successful.add(header);
          }
        }
        assertThat(transformed).containsAll(loaded);
        PreloadOrderingTest.assertOrdered(loaded, successful);
        System.out.printf(
            "Corpus ordering: %d loaded classes, zero parent inversions%n", loaded.size());
      } finally {
        TestAgent.getInstrumentation().removeTransformer(observer);
        RecordingListener.INSTANCE.reset();
      }
    }
  }
}
