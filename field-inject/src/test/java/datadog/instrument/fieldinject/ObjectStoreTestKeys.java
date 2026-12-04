package datadog.instrument.fieldinject;

import java.lang.reflect.Proxy;
import java.util.Map;

/** Key fixtures that do not require bootstrap class injection. */
final class ObjectStoreTestKeys {
  private ObjectStoreTestKeys() {}

  /** Creates a map-backed accessor, simulating a field-injected key. */
  static Object fastPathKey(Class<?> keyType, Map<Integer, Object> backing) {
    return Proxy.newProxyInstance(
        keyType.getClassLoader(),
        new Class<?>[] {keyType},
        (proxy, method, args) -> {
          int id = (Integer) args[0];
          if (args.length == 1) {
            return backing.get(id);
          }
          if (args[1] == null) {
            backing.remove(id);
          } else {
            backing.put(id, args[1]);
          }
          return null;
        });
  }
}
