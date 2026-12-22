package datadog.instrument.fieldinject;

import static java.util.concurrent.TimeUnit.MICROSECONDS;

import datadog.instrument.classinject.ClassInjector;
import datadog.instrument.classinject.ClassPreloader;
import datadog.instrument.testing.TestAgent;
import java.lang.instrument.Instrumentation;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Cold cost of enabling, one call per fresh JVM. Opt-in:
 *
 * <pre>
 * ./gradlew :field-inject:jmh -PjmhIncludes=EnableCostBenchmark
 * </pre>
 *
 * <ul>
 *   <li>{@code oneArg}: {@code enableFieldInjection(inst)}, dispatch only;
 *   <li>{@code keys19}: {@code enableFieldInjection} with the spec's 19 key types, adding warm-up,
 *       the transformer and preloading;
 *   <li>{@code classInjection}: just {@code ClassInjector.enableClassInjection} (boot glue);
 *   <li>{@code preloading}: class injection plus {@code ClassPreloader.enableClassPreloading} with
 *       a no-op listener (bridge injection and the {@code ClassLoader} retransform).
 * </ul>
 *
 * The difference between {@code keys19} and {@code oneArg} plus {@code preloading} approximates the
 * decider warm-up and transformer registration.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(MICROSECONDS)
@Fork(
    value = 10,
    jvmArgs = {"-Xms1g", "-Xmx1g", "-XX:+UseParallelGC"})
@Warmup(iterations = 0)
@Measurement(iterations = 1)
public class EnableCostBenchmark {

  @Param({"oneArg", "keys19", "classInjection", "preloading"})
  public String variant;

  @Benchmark
  public void enable() {
    Instrumentation inst = TestAgent.getInstrumentation();
    switch (variant) {
      case "oneArg":
        FieldInjector.enableFieldInjection(inst);
        break;
      case "keys19":
        FieldInjector.enableFieldInjection(inst, PreloadCorpusBenchmark.storeMap(), name -> false);
        break;
      case "classInjection":
        ClassInjector.enableClassInjection(inst);
        break;
      case "preloading":
        ClassInjector.enableClassInjection(inst);
        ClassPreloader.enableClassPreloading(
            inst, (loader, access, className, superClass, interfaces) -> null);
        break;
      default:
        throw new IllegalArgumentException(variant);
    }
  }
}
