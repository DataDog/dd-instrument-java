package datadog.instrument.classinject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import javax.annotation.Nullable;

/** Records every definition it observes; tests switch its behaviour and filter by loader. */
final class RecordingListener implements ClassDefinitionListener {
  static final RecordingListener INSTANCE = new RecordingListener();

  static final class Record {
    final ClassLoader loader;
    final int access;
    final String className;
    final Class<?> superClass;
    final Class<?>[] interfaces;

    Record(
        @Nullable ClassLoader loader,
        int access,
        String className,
        @Nullable Class<?> superClass,
        Class<?>[] interfaces) {
      this.loader = loader;
      this.access = access;
      this.className = className;
      this.superClass = superClass;
      this.interfaces = interfaces;
    }
  }

  private final List<Record> records = new CopyOnWriteArrayList<>();
  private volatile Function<Record, Object> behaviour = r -> null;

  RecordingListener() {}

  @Override
  public Object beforeDefine(
      @Nullable ClassLoader loader,
      int access,
      String className,
      @Nullable Class<?> superClass,
      Class<?>[] interfaces) {
    Record record = new Record(loader, access, className, superClass, interfaces);
    records.add(record);
    return behaviour.apply(record);
  }

  /** Switches what the listener returns (or throws) for each definition. */
  void behave(Function<Record, Object> behaviour) {
    this.behaviour = behaviour;
  }

  List<Record> recordsFor(@Nullable ClassLoader loader) {
    List<Record> result = new ArrayList<>();
    for (Record record : records) {
      if (record.loader == loader) {
        result.add(record);
      }
    }
    return result;
  }

  void reset() {
    behaviour = r -> null;
    records.clear();
  }
}
