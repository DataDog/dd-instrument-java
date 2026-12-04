package datadog.instrument.fieldinject;

import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.BOOT_DISPATCH;
import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.BOOT_KEY_WITH_VALUE;
import static datadog.instrument.fieldinject.ObjectStoreDispatchTestSupport.injectCopy;
import static datadog.instrument.fieldinject.ObjectStoreIds.objectStoreId;
import static datadog.instrument.fieldinject.ObjectStoreTestKeys.fastPathKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ASM9;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.tabletest.junit.TableTest;

class ObjectStoreDispatchTransformationTest {
  @BeforeAll
  static void initializeBootstrapDispatch() throws Exception {
    ObjectStoreDispatchTestSupport.initialize(BOOT_DISPATCH);
  }

  @TableTest({
    "boot ",
    "false",
    "true "
  })
  void transformSelectsAccessorMethods(boolean boot) throws Exception {
    Class<?> keyType =
        boot ? BOOT_KEY_WITH_VALUE : Class.forName("datadog.instrument.fieldinject.KeyWithValue");
    Class<?> storeType = transformedStore(boot);
    Object store =
        storeType
            .getMethod("of", String.class, String.class)
            .invoke(null, "test.Transformed.Key." + boot, "test.Transformed.Value");
    Method get = storeType.getMethod("get", Object.class);
    Method put = storeType.getMethod("put", Object.class, Object.class);
    Method getOrPut = storeType.getMethod("getOrPut", Object.class, Object.class);
    Method compute = storeType.getMethod("getOrCompute", Object.class, Function.class);
    Method remove = storeType.getMethod("remove", Object.class);
    Map<Integer, Object> fields = new HashMap<>();
    Object injectedKey = fastPathKey(keyType, fields);

    Object fallbackKey = new Object();
    for (Object key : new Object[] {fallbackKey, injectedKey}) {
      assertThat(get.invoke(store, key)).isNull();
      put.invoke(store, key, "value");
      if (key == injectedKey) {
        assertThat(fields).containsValue("value");
      }
      assertThat(getOrPut.invoke(store, key, "ignored")).isEqualTo("value");
      assertThat(remove.invoke(store, key)).isEqualTo("value");
      assertThat(compute.invoke(store, key, (Function<Object, Object>) k -> "computed"))
          .isEqualTo("computed");
      assertThat(get.invoke(store, key)).isEqualTo("computed");
      assertThat(remove.invoke(store, key)).isEqualTo("computed");
      assertThat(getOrPut.invoke(store, key, "new")).isEqualTo("new");
    }
    int storeId = objectStoreId("test.Transformed.Key." + boot, "test.Transformed.Value");
    assertThat(GlobalObjectStore.get(fallbackKey, storeId)).isEqualTo("new");
    // Static cleanup remains callable and preserves this test's live global and injected values.
    storeType.getMethod("removeStaleEntries").invoke(null);
    assertThat(GlobalObjectStore.get(fallbackKey, storeId)).isEqualTo("new");
    assertThat(get.invoke(store, fallbackKey)).isEqualTo("new");
    assertThat(get.invoke(store, injectedKey)).isEqualTo("new");
    remove.invoke(store, fallbackKey);
    remove.invoke(store, injectedKey);
  }

  /** Transforms an isolated copy so other suites keep using the original ObjectStore. */
  private static Class<?> transformedStore(boolean boot) throws Exception {
    String original = "datadog.instrument.fieldinject.ObjectStore";
    String name = original + (boot ? "$BootDispatchTest" : "$LocalDispatchTest");
    String dispatchClass =
        boot
            ? BOOT_DISPATCH.getName().replace('.', '/')
            : "datadog/instrument/fieldinject/ObjectStoreDispatch";
    return injectCopy(
        new ClassReader(original),
        name,
        ObjectStore.class.getClassLoader(),
        visitor ->
            new ClassVisitor(ASM9, visitor) {
              @Override
              public MethodVisitor visitMethod(
                  int access,
                  String name,
                  String descriptor,
                  String signature,
                  String[] exceptions) {
                MethodVisitor mv =
                    super.visitMethod(access, name, descriptor, signature, exceptions);
                if ((access & ACC_STATIC) != 0) {
                  return mv;
                }
                return new RedirectToDispatch(mv, dispatchClass);
              }
            });
  }

  private static final class RedirectToDispatch extends MethodVisitor {
    private final String dispatchClass;

    RedirectToDispatch(MethodVisitor mv, String dispatchClass) {
      super(ASM9, mv);
      this.dispatchClass = dispatchClass;
    }

    @Override
    public void visitMethodInsn(
        int opcode, String owner, String name, String descriptor, boolean isInterface) {
      if (opcode == INVOKESTATIC
          && owner.equals("datadog/instrument/fieldinject/GlobalObjectStore")) {
        owner = dispatchClass;
      }
      super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
    }
  }
}
