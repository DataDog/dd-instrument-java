# Field injection: implementation and benchmark recap

Date: 2026-12-22

## Status

The library feature, compatibility checks, shaded-jar checks, and planned measurements are complete.
The final accessor measurements and this recap are included in the same commit. Remaining integration
work is collecting the build-time store index and supplying it from a caller such as dd-trace-java.

The original inputs were the [design](2026-12-21-field-inject-preload-hierarchy-design.md) and
[implementation plan](2026-12-21-field-inject-preload-hierarchy.md). The plan now records completion
and validation. The [benchmark report](field-inject/benchmarks/2026-12-22-results.md) contains the
full protocols, limitations, comparisons, and reproduction commands.

## What we implemented

- **Definition hook and preloading:** a boot-visible `java.lang.$Datadog$DefineHook` bridge patches
  both relevant `ClassLoader.defineClass` overloads. It handles byte arrays and direct buffers;
  heap buffers continue through the byte-array path. Superclasses and direct interfaces load before
  the child reaches transformers, without initialization. Hook failures are contained.
- **Definition context:** a bounded, name/loader-checked per-thread handoff carries the listener's
  decision into the transformer. Pending entries contain strings and a compact payload, without
  retaining classes or loaders. A shared recursion guard protects both preloads and fallback walks.
- **Store registry and decider:** an immutable snapshot groups store ordinals by key type and uses
  the existing packed `ObjectStore` IDs. One `ClassValue<InjectionState>` records applicability and
  actual inherited field coverage. Marker replay avoids an external result map or definition-exit hook.
- **Transformer and lifecycle:** the new `enableFieldInjection(Instrumentation,
  Map<String, Set<String>>, Predicate<String>)` overload selects dispatch, installs the injector,
  and enables preloading. Empty indexes avoid preloading. Local dispatch still supports preloading
  when boot dispatch fails; failed preloading leaves the incomplete path available.
- **Fields and accessors:** generated fields are private, volatile, transient, and synthetic;
  accessors are public and synthetic. Own store IDs use fields, inherited IDs delegate to `super`,
  and other IDs fall back to the weak store. Hierarchy mismatches and reserved-member conflicts
  skip injection.
- **Serialization and JVM compatibility:** default `serialVersionUID` is computed from the original
  interfaces and members. Explicit UIDs stay unchanged, enums and records retain their special
  behavior, and computation failure discards the whole injection. The ASM 9.11.1 helper retains its
  license header and only the planned package, visibility, and null-name changes.
- **Delivery:** fixed aggregate shading to preserve existing Java 8+ frames while still computing
  frames when upgrading older bytecode. Added a regression check against the shaded distributable
  with no unshaded project modules on its classpath.

## Decisions and contracts to preserve

1. **Use actual loaded parents on the normal path.** Never load classes inside the injector's
   transformer or predict a parent's field coverage. Bytecode hierarchy checks protect decisions
   against earlier transformers changing the input.
2. **Keep configuration fixed after enable.** The first successful enable wins. The one-argument
   overload supplies an empty index, so calling it first prevents a later call from adding stores.
   The caller's map and sets are not retained; unindexed runtime stores use weak storage.
3. **Keep the fallback conservative.** Definitions without a complete context use class resources
   and a 4,096-slot cache of resolved summaries. They use `KeyWithValue$Detached`, declare without
   predicted inherited coverage, and default to weak access. Unreadable parents contribute no key
   bits but make serializability unknown, which triggers UID preservation when injection is needed.
4. **Register the injector as non-retransformable.** JVM-cached post-injection bytes retain layout
   on retransformation. Explicit redefinition reapplies the original layout from input bytes and
   relevant real parents; interfaces introduced by later transformers do not expand that layout.
5. **Retain `lookupswitch`.** Chains improve selected C1 cases but regress the interpreter and have
   no consistent C2 advantage. The initially promising one-store C2 getter result did not reproduce
   in the longer confirmation run.
6. **Retain volatile fields.** Publication through the unlocked read path is a correctness
   requirement. Plain fields were measured only as a benchmark alternative.
7. **Keep the existing failed-preload fallback walk.** The measured optional-dependency workload
   did not justify adding the speculative shortcut. Detached guarded-`super` dispatch also remains
   a future idea, not an implemented optimization.
8. **Visibility remains the caller's responsibility.** Callers must make the selected marker and
   dispatch types resolvable. Index names use `Class.getName()` form; the ignore predicate receives
   internal names and must be deterministic, thread-safe, and must not load classes.

## Correctness and delivery validation

Both modules passed their complete checks on Java **8, 11, 17, 21, and 25**:

- 158 field-inject tests and 39 class-inject tests per JVM, with expected version-specific skips;
  a separate-agent test checks nested definitions across JPLIS agent boundaries.
- The corpus loaded **10,040 classes with zero parent-order inversions and zero decision-oracle
  mismatches**. The oracle test injected 527 classes after explicitly loading its JDK parents before enable.
- Tests cover failed enables and retries, local dispatch, pre-agent parents, nested/concurrent
  loading, stale context bounds and loader collection, resource cycles, incomplete definitions,
  reserved members, upstream superclass changes, old class files, and later interface additions.
- Serialization tests compare uninstrumented copies, perform cross-loader reads, and check
  redefinition and record UID behavior.
- Shaded-jar checks on all five JVMs verify real field access, UID preservation, retransformation,
  and redefinition. Public API documentation builds successfully.

Validation commands used:

```sh
./gradlew --no-configuration-cache :field-inject:check :class-inject:check :field-inject:jar
./gradlew --no-configuration-cache :spotlessApply :check :javadoc
```

`--no-configuration-cache` avoids the Spotless configuration-cache serialization issue encountered
during this work. The vendored helper has a narrowly scoped SpotBugs constructor filter, preserving
the upstream source's deliberate subclass check. Benchmark-only public JMH parameters have their
own targeted annotation.

## Benchmark summary

Machine: Apple M1 Max, AArch64, 10 cores, 64 GiB RAM, macOS 27.3. Corpus runs used Azul Zulu
17.0.21.1, 21.0.13.1, and 25.0.5.1. Measurements ran sequentially after the user gave the go-ahead;
no CPU affinity or clock locking was applied. Earlier short harness checks were excluded.

### Class loading and enable cost

Three fresh forks × eight fresh-loader passes per configuration, seed 42,
`-Xms1g -Xmx1g -XX:+UseParallelGC`. Warm time is the median of the per-fork medians over passes 1–7.
Fresh-JVM enable cost was measured separately, before a corpus scan.

| JDK | No agent, warm ms | Dispatch only, warm ms | Full injection, warm ms | Full − dispatch ms | Fresh-JVM full enable ms |
|---|---:|---:|---:|---:|---:|
| 17 | 802.2 | 817.2 | 894.3 | 77.1 | 48.6 |
| 21 | 806.8 | 825.0 | 905.2 | 80.3 | 55.3 |
| 25 | 778.5 | 792.4 | 876.3 | 83.9 | 68.1 |

- The normal path made **zero class-resource lookups** and stayed around 892–895 ms with requested
  resource-delay settings of 0, 50, and 200 µs on Java 17.
- The incomplete-only path made **2,518 lookups/pass** and rose from 980.6 to 1,218.8 to 1,697.9 ms.
  The delay settings use `parkNanos` and are not calibrated lookup durations.
- Omitting Reactor produced eight failed-preload contexts/pass; none of those definitions later
  succeeded. Failed-context fallback work was about 0.445–2.853 ms/pass across the delay settings.
- Post-GC fallback histograms had **2,601 occupied entries in the 4,096-slot cache**. Entry objects,
  summary objects, and the slot array total 162,080 bytes, excluding referenced strings/bitsets and
  other class-loading state. This corpus did not saturate the cache.
- These are complete implementation costs. The design's older spike tables describe different
  stages and are not direct baselines for the final feature.

### Accessors and volatile fields

The Java 17 runtime measurements cover **296 configurations, 896 fresh forks, and 2,752 measured
iterations**, including interpreter/C1/C2 matrices, volatile/plain comparisons, and a focused repeat.
All forks completed successfully; setup verifies every round-trip.

- Chains cost roughly 2–5% more in the interpreter when aggregated across matched contexts.
- Selected monomorphic two-store C1 paths improved by roughly 8–16%; the result was not a broad
  win across receiver types, paths, and tiers.
- The longer five-fork C2 repeat tied the common one-store getter: **1.885 ± 0.035 ns for switch
  versus 1.886 ± 0.038 ns for chain**. This did not reproduce the initial small chain advantage.
- The AArch64 volatile comparison measured get at **1.878 vs 1.229 ns** and put at **1.729 vs
  1.685 ns**, volatile vs plain. These include JVM optimizations and harness overhead, not isolated
  hardware-barrier latency. The small write difference is close to the displayed uncertainty.

The accessor harness calls generated methods directly, with local weak dispatch; it does not measure
the whole boot-dispatch `ObjectStore` path. JMH error intervals use iteration samples, with fork
grouping retained in the raw data. No production changes followed these measurements.

## Artifacts and commit landmarks

- [Measurement report](field-inject/benchmarks/2026-12-22-results.md)
- [Corpus/startup samples](field-inject/benchmarks/2026-12-22-corpus.csv)
- [Accessor samples, including fork and iteration data](field-inject/benchmarks/2026-12-22-accessors.csv)
- [Benchmark usage and reproduction](field-inject/BENCHMARKS.md)
- Local ignored logs, commands, JSON, and metadata:
  `field-inject/build/results/field-inject-20261222/`.
- Local ignored histograms: `field-inject/build/preload-benchmark/`.

Implementation landmarks:

| Commit | Work |
|---|---|
| `b7fc64e` | Boot define-hook glue |
| `81936d0` | ClassLoader patch and lifecycle |
| `7394d40` | Parent preloading and definition context |
| `806666f` | Corpus ordering check |
| `a41a6c4` | Store registry |
| `866eca0` | Loaded-class applicability cache |
| `da0ea5e` | Decisions and coverage replay |
| `14371b9` | Transformer/enable wiring |
| `0c1a9e1` | Fields and accessors |
| `61f9a24` | UID preservation |
| `c117fba` | Shaded delivery fix and checks |
| `094ca03` | Corpus/startup measurements and benchmark JVM selection |

The final accessor report, its raw samples, the completed plan/design notes, and this recap follow
those commits together. Signing failures paused work as requested; signing was never bypassed.

## Next steps

1. **Review the branch and prepare a PR.** Library implementation and planned measurements are
   complete; no additional benchmark run is required to finish this scope.
2. **Design and implement build-time index collection/generation as a separate follow-up.** Supply
   the key/value map at the first enable call. Automatic index generation was explicitly outside
   this feature's scope.
3. **Wire an integrating agent, such as dd-trace-java.** Ensure marker/dispatch visibility, choose
   the fixed ignore predicate (including generated proxies), and enable before bulk application
   loading. Use the three-argument API from the outset when fields are desired.
4. **Preserve the fallback and serialization contracts during integration.** Do not introduce
   transform-time class loading, late registry additions, predicted coverage, or plain fields.
   Rerun the module and shaded checks after code changes.
5. **Optional performance follow-ups:** profile individual enable steps if startup cost becomes
   a priority; investigate C1-specific shape tradeoffs or additional architectures/JDKs if a concrete
   deployment calls for it. Keep any new timing runs isolated from other benchmarks and report
   both gains and regressions before changing the production shape.
