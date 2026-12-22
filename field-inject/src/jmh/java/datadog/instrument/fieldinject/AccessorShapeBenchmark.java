package datadog.instrument.fieldinject;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.objectweb.asm.Opcodes.*;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Accessor id dispatch shape: {@code lookupswitch} (what {@code FieldInjectPatch} emits) vs an
 * if/else {@code if_icmpne} chain (dd-trace-java's shape), for 1, 2 and 4 declared stores; hit (own
 * field) and miss (default to {@code super} or to a weak-store stand-in); monomorphic and
 * megamorphic call sites; {@code volatile} vs plain fields on the hit path (for the record only).
 * The accessors are generated here, mirroring {@code FieldInjectPatch}, so production has no flags.
 *
 * <p>Opt-in; C2 by default, the nested subclasses run the interpreter and C1:
 *
 * <pre>
 * ./gradlew :field-inject:jmh -PjmhIncludes=AccessorShapeBenchmark
 * </pre>
 */
@SuppressFBWarnings("DP_CREATE_CLASSLOADER_INSIDE_DO_PRIVILEGED") // generated accessor classes
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class AccessorShapeBenchmark {

  /** Same shape as {@code KeyWithValue}'s accessors. */
  public interface Accessor {
    Object get(int id);

    void put(int id, Object value);
  }

  /** Stand-in for the dispatch's weak store at the root of an accessor chain. */
  public static final class Weak {
    private Weak() {}

    public static Object weakGet(Object key, int id) {
      return null;
    }

    public static void weakPut(Object key, int id, Object value) {}
  }

  @Param({"switch", "ifelse"})
  public String shape;

  @Param({"1", "2", "4"})
  public int stores;

  @Param({"true", "false"})
  public boolean volatileFields;

  @Param({"super", "weak"})
  public String miss;

  private static final int MEGAMORPHIC = 4;

  private Accessor mono;
  private final Accessor[] mega = new Accessor[MEGAMORPHIC];
  private int hitId;
  private int missId;
  private final Object value = new Object();
  private int next;

  @Setup
  public void setUp() throws Exception {
    // packed-id-like keys, spread out like real store ids
    int[] ids = new int[stores];
    for (int i = 0; i < stores; i++) {
      ids[i] = ((i + 2) << 16) | (i + 1);
    }
    hitId = ids[stores - 1];
    missId = (99 << 16) | 99;
    GeneratedLoader loader = new GeneratedLoader();
    for (int c = 0; c < MEGAMORPHIC; c++) {
      String pkg = "bench/accessor/c" + c + "/";
      String base = pkg + "Base";
      loader.define(base, accessorClass(base, "java/lang/Object", new int[] {missId}, false));
      String leaf = pkg + "Leaf";
      Class<?> type = loader.define(leaf, accessorClass(leaf, base, ids, "super".equals(miss)));
      mega[c] = (Accessor) type.getConstructor().newInstance();
    }
    mono = mega[0];
  }

  @Benchmark
  public Object getHit() {
    return mono.get(hitId);
  }

  @Benchmark
  public Object getMiss() {
    return mono.get(missId);
  }

  @Benchmark
  public void putHit() {
    mono.put(hitId, value);
  }

  @Benchmark
  public Object getHitMegamorphic() {
    Accessor accessor = mega[next++ & (MEGAMORPHIC - 1)];
    return accessor.get(hitId);
  }

  @Benchmark
  public Object getMissMegamorphic() {
    Accessor accessor = mega[next++ & (MEGAMORPHIC - 1)];
    return accessor.get(missId);
  }

  /** Interpreter only. */
  @Fork(value = 2, jvmArgsAppend = "-Xint")
  public static class Interpreter extends AccessorShapeBenchmark {}

  /** C1 only. */
  @Fork(value = 2, jvmArgsAppend = "-XX:TieredStopAtLevel=1")
  public static class C1 extends AccessorShapeBenchmark {}

  /**
   * A public class with one field per id and accessors dispatching on the id; the default goes to
   * {@code super} or the weak stand-in. The root (super = Object) always uses the weak stand-in.
   */
  private byte[] accessorClass(String name, String superName, int[] ids, boolean delegate) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    String accessor = Accessor.class.getName().replace('.', '/');
    cw.visit(
        V1_8,
        ACC_PUBLIC | ACC_SUPER,
        name,
        null,
        superName,
        "java/lang/Object".equals(superName) ? new String[] {accessor} : null);
    int fieldAccess =
        ACC_PRIVATE | ACC_TRANSIENT | ACC_SYNTHETIC | (volatileFields ? ACC_VOLATILE : 0);
    for (int i = 0; i < ids.length; i++) {
      cw.visitField(fieldAccess, "f" + i, "Ljava/lang/Object;", null, null).visitEnd();
    }
    MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();
    emit(cw, name, superName, ids, delegate, false);
    emit(cw, name, superName, ids, delegate, true);
    cw.visitEnd();
    return cw.toByteArray();
  }

  private void emit(
      ClassWriter cw, String owner, String superName, int[] ids, boolean delegate, boolean put) {
    String method = put ? "put" : "get";
    String descriptor = put ? "(ILjava/lang/Object;)V" : "(I)Ljava/lang/Object;";
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_SYNTHETIC, method, descriptor, null, null);
    mv.visitCode();
    Label fallback = new Label();
    Label[] cases = new Label[ids.length];
    for (int i = 0; i < ids.length; i++) {
      cases[i] = new Label();
    }
    if ("switch".equals(shape)) {
      mv.visitVarInsn(ILOAD, 1);
      mv.visitLookupSwitchInsn(fallback, ids, cases);
    } else {
      for (int i = 0; i < ids.length; i++) {
        Label nextTest = i + 1 < ids.length ? new Label() : fallback;
        mv.visitVarInsn(ILOAD, 1);
        mv.visitLdcInsn(ids[i]);
        mv.visitJumpInsn(IF_ICMPNE, nextTest);
        mv.visitJumpInsn(GOTO, cases[i]);
        if (nextTest != fallback) {
          mv.visitLabel(nextTest);
          mv.visitFrame(F_SAME, 0, null, 0, null);
        }
      }
    }
    for (int i = 0; i < ids.length; i++) {
      mv.visitLabel(cases[i]);
      mv.visitFrame(F_SAME, 0, null, 0, null);
      mv.visitVarInsn(ALOAD, 0);
      if (put) {
        mv.visitVarInsn(ALOAD, 2);
        mv.visitFieldInsn(PUTFIELD, owner, "f" + i, "Ljava/lang/Object;");
        mv.visitInsn(RETURN);
      } else {
        mv.visitFieldInsn(GETFIELD, owner, "f" + i, "Ljava/lang/Object;");
        mv.visitInsn(ARETURN);
      }
    }
    mv.visitLabel(fallback);
    mv.visitFrame(F_SAME, 0, null, 0, null);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitVarInsn(ILOAD, 1);
    if (put) {
      mv.visitVarInsn(ALOAD, 2);
    }
    if (delegate) {
      mv.visitMethodInsn(INVOKESPECIAL, superName, method, descriptor, false);
    } else {
      String weak = Weak.class.getName().replace('.', '/');
      mv.visitMethodInsn(
          INVOKESTATIC,
          weak,
          put ? "weakPut" : "weakGet",
          put
              ? "(Ljava/lang/Object;ILjava/lang/Object;)V"
              : "(Ljava/lang/Object;I)Ljava/lang/Object;",
          false);
    }
    mv.visitInsn(put ? RETURN : ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  private static final class GeneratedLoader extends ClassLoader {
    GeneratedLoader() {
      super(AccessorShapeBenchmark.class.getClassLoader());
    }

    Class<?> define(String internalName, byte[] bytecode) {
      return defineClass(internalName.replace('/', '.'), bytecode, 0, bytecode.length);
    }
  }
}
