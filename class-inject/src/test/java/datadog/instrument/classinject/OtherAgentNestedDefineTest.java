package datadog.instrument.classinject;

import static datadog.instrument.classinject.HierarchyFixtures.clazz;
import static org.assertj.core.api.Assertions.assertThat;

import datadog.instrument.classinject.HierarchyFixtures.MapLoader;
import datadog.instrument.testing.TestAgent;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Only runs in the {@code otherAgentTest} task, where a second agent is attached. */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // test loaders
class OtherAgentNestedDefineTest {

  @Test
  void defineNestedInOtherAgentTransformer() throws Exception {
    PreloadTestSupport.enable();
    Map<String, byte[]> bytecode = new HashMap<>();
    bytecode.put("otheragent/P", clazz("otheragent/P", "java/lang/Object"));
    bytecode.put("otheragent/A", clazz("otheragent/A", "otheragent/P"));
    bytecode.put("otheragent/X", clazz("otheragent/X", "otheragent/P"));
    MapLoader loader = new MapLoader(bytecode);
    OrderRecordingTransformer transformer = new OrderRecordingTransformer(l -> l == loader);
    TestAgent.getInstrumentation().addTransformer(transformer);
    try {
      Class.forName("otheragent.A", false, loader);
    } finally {
      TestAgent.getInstrumentation().removeTransformer(transformer);
    }

    assertThat(System.getProperty("otheragent.failure")).isNull();
    // the other agent's transformer did load X while A was in the class-file-load hook
    assertThat(transformer.order).contains("otheragent/A", "otheragent/X");
    assertThat(transformer.contexts.get("otheragent/A").complete()).isTrue();
    assertThat(transformer.contexts.get("otheragent/X").complete()).isTrue();
  }
}
