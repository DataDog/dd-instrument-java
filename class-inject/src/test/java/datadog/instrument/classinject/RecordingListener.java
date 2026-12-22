package datadog.instrument.classinject;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.annotation.Nullable;

final class RecordingListener implements ClassDefinitionListener {
  static final RecordingListener INSTANCE = new RecordingListener();
  private final Queue<Record> records = new ConcurrentLinkedQueue<>();
  private volatile ClassDefinitionListener behavior;

  void reset() {
    behavior = null;
    records.clear();
  }

  void behavior(ClassDefinitionListener next) {
    behavior = next;
  }

  List<Record> records(ClassLoader loader) {
    List<Record> result = new ArrayList<>();
    for (Record record : records) {
      if (record.loader == loader) {
        result.add(record);
      }
    }
    return result;
  }

  @Override
  public Object beforeDefine(
      ClassLoader loader,
      int access,
      String name,
      @Nullable Class<?> parent,
      Class<?>[] interfaces) {
    records.add(new Record(loader, access, name, parent, interfaces));
    ClassDefinitionListener current = behavior;
    return current == null ? null : current.beforeDefine(loader, access, name, parent, interfaces);
  }

  static final class Record {
    final ClassLoader loader;
    final int access;
    final String name;
    @Nullable final Class<?> parent;
    final Class<?>[] interfaces;

    Record(
        ClassLoader loader,
        int access,
        String name,
        @Nullable Class<?> parent,
        Class<?>[] interfaces) {
      this.loader = loader;
      this.access = access;
      this.name = name;
      this.parent = parent;
      this.interfaces = interfaces;
    }
  }
}
