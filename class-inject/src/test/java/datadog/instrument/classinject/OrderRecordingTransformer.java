package datadog.instrument.classinject;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassHeader;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class OrderRecordingTransformer implements ClassFileTransformer {
  final List<ClassHeader> order = Collections.synchronizedList(new ArrayList<>());
  private final ClassLoader target;

  OrderRecordingTransformer(ClassLoader target) {
    this.target = target;
  }

  @Override
  public byte[] transform(
      ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
    if (loader == target && redefined == null) {
      order.add(ClassFile.header(bytes));
    }
    return null;
  }
}
