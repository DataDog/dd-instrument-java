package datadog.instrument.fieldinject;

import static datadog.instrument.glue.ObjectStoreGlue.*;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.objectweb.asm.Opcodes.*;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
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

/** Compares accessor dispatch and field visibility with benchmark-only bytecode alternatives. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Warmup(iterations = 3)
@Measurement(iterations = 5)
@Fork(3)
@SuppressFBWarnings(
    value = "PA_PUBLIC_PRIMITIVE_ATTRIBUTE",
    justification =
        "JMH's generated harness requires public @Param fields; functional validation sets the same inputs.")
public class AccessorShapeBenchmark {
  @Param({"switch", "chain"})
  public String shape;

  @Param({"1", "2", "4"})
  public int stores;

  @Param({"1", "8"})
  public int types;

  @Param({"first", "miss"})
  public String path;

  @Param({"weak", "super"})
  public String fallback;

  @Param({"true"})
  public boolean volatileFields;

  private Accessors[] keys;
  private int id;
  private int cursor;
  private final Object value = new Object();

  /** Same signatures as KeyWithValue, to call generated accessors without a reflection bridge. */
  public interface Accessors {
    Object $get$__dd_instrument$(int id);

    void $put$__dd_instrument$(int id, Object value);
  }

  /** Validates generated alternatives without running timed benchmark loops. */
  public static void main(String[] args) throws Exception {
    int checked = 0;
    for (String shape : new String[] {"switch", "chain"}) {
      for (int stores : new int[] {1, 2, 4}) {
        for (int types : new int[] {1, 8}) {
          for (String path : new String[] {"first", "last", "miss"}) {
            for (String fallback : new String[] {"weak", "super"}) {
              for (boolean visibility : new boolean[] {true, false}) {
                AccessorShapeBenchmark sample = new AccessorShapeBenchmark();
                sample.shape = shape;
                sample.stores = stores;
                sample.types = types;
                sample.path = path;
                sample.fallback = fallback;
                sample.volatileFields = visibility;
                sample.setup();
                if (sample.get() != sample.value) {
                  throw new AssertionError("get failed");
                }
                sample.put();
                checked++;
              }
            }
          }
        }
      }
    }
    System.out.println("Validated accessor configurations: " + checked);
  }

  @Setup
  public void setup() throws Exception {
    Set<String> values = new LinkedHashSet<>();
    for (int i = 0; i <= stores; i++) {
      values.add("benchmark.Value" + i);
    }
    InjectableStores index =
        InjectableStores.snapshot(Collections.singletonMap("benchmark.Key", values));
    FieldInjectPatch patch =
        new FieldInjectPatch(
            index,
            "datadog/instrument/fieldinject/ObjectStoreDispatch",
            "datadog/instrument/fieldinject/KeyWithValue");
    Loader loader = newLoader();
    String parent = "java/lang/Object";
    if (fallback.equals("super")) {
      parent = "benchmark/AccessorParent";
      byte[] bytes =
          patch.inject(
              original(parent, "java/lang/Object", false),
              null,
              null,
              new InjectDecision(new long[] {1L << stores}, false, false, false));
      loader.define(parent, alternative(bytes));
    }
    keys = new Accessors[types];
    id = index.storeId(path.equals("miss") ? stores : path.equals("last") ? stores - 1 : 0);
    for (int i = 0; i < types; i++) {
      String name = "benchmark/AccessorKey" + i;
      byte[] bytes =
          patch.inject(
              original(name, parent, true),
              null,
              null,
              new InjectDecision(
                  new long[] {(1L << stores) - 1}, fallback.equals("super"), false, false));
      keys[i] =
          (Accessors)
              loader.define(name, alternative(bytes)).getDeclaredConstructor().newInstance();
      keys[i].$put$__dd_instrument$(id, value);
      if (keys[i].$get$__dd_instrument$(id) != value) {
        throw new AssertionError("Accessor did not round-trip");
      }
    }
  }

  @Benchmark
  public Object get() {
    return keys[cursor++ & (keys.length - 1)].$get$__dd_instrument$(id);
  }

  @Benchmark
  public void put() {
    keys[cursor++ & (keys.length - 1)].$put$__dd_instrument$(id, value);
  }

  private byte[] alternative(byte[] bytes) {
    ClassNode node = new ClassNode();
    new ClassReader(bytes).accept(node, 0);
    if (shape.equals("chain")) {
      for (MethodNode method : node.methods) {
        for (AbstractInsnNode instruction = method.instructions.getFirst();
            instruction != null;
            instruction = instruction.getNext()) {
          if (instruction instanceof LookupSwitchInsnNode) {
            LookupSwitchInsnNode dispatch = (LookupSwitchInsnNode) instruction;
            InsnList chain = new InsnList();
            for (int i = 0; i < dispatch.keys.size(); i++) {
              LabelNode next = new LabelNode();
              chain.add(new VarInsnNode(ILOAD, 1));
              chain.add(new LdcInsnNode(dispatch.keys.get(i)));
              chain.add(new JumpInsnNode(IF_ICMPNE, next));
              appendBody(chain, dispatch.labels.get(i));
              chain.add(next);
              chain.add(new FrameNode(F_SAME, 0, null, 0, null));
            }
            appendBody(chain, dispatch.dflt);
            method.instructions = chain;
            break;
          }
        }
      }
    }
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    node.accept(
        new ClassVisitor(ASM9, writer) {
          @Override
          public FieldVisitor visitField(
              int access, String name, String descriptor, String signature, Object constant) {
            if (!volatileFields && name.startsWith(FIELD_PREFIX)) {
              access &= ~ACC_VOLATILE;
            }
            return super.visitField(access, name, descriptor, signature, constant);
          }
        });
    return writer.toByteArray();
  }

  private static void appendBody(InsnList target, AbstractInsnNode start) {
    for (AbstractInsnNode instruction = start;
        instruction != null;
        instruction = instruction.getNext()) {
      int opcode = instruction.getOpcode();
      if (opcode >= 0) {
        target.add(instruction.clone(Collections.emptyMap()));
      }
      if (opcode == RETURN || opcode == ARETURN) {
        return;
      }
    }
    throw new AssertionError("Accessor body has no return");
  }

  private static Loader newLoader() {
    return new Loader();
  }

  private static byte[] original(String name, String parent, boolean bridge) {
    ClassWriter writer = new ClassWriter(0);
    writer.visit(
        V1_8,
        ACC_PUBLIC,
        name,
        null,
        parent,
        bridge
            ? new String[] {AccessorShapeBenchmark.class.getName().replace('.', '/') + "$Accessors"}
            : new String[0]);
    MethodVisitor init = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(1, 1);
    init.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }

  private static final class Loader extends ClassLoader {
    Class<?> define(String name, byte[] bytes) {
      return defineClass(name.replace('/', '.'), bytes, 0, bytes.length);
    }
  }
}
