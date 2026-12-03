package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.BOOT_DISPATCH;
import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.BOOT_KEY_WITH_VALUE;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

class BootstrapDispatchTest extends LocalDispatchTest {
  @BeforeAll
  static void initializeBootstrapDispatch() throws Exception {
    assertThat(BOOT_KEY_WITH_VALUE.getClassLoader()).isNull();
    assertThat(BOOT_DISPATCH.getClassLoader()).isNull();
    ObjectStoreDispatchTestSupport.initialize(BOOT_DISPATCH);
  }

  @Override
  @BeforeEach
  void loadGeneratedClasses() throws Exception {
    loadGeneratedClasses(BOOT_KEY_WITH_VALUE, BOOT_DISPATCH);
  }
}
