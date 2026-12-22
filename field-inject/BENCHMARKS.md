# Field injection measurements

Run the corpus harness with `./gradlew --no-configuration-cache :field-inject:preloadBenchmark`.
Select Java 17 (default), 21 or 25 with `-Ppreload.javaVersion=21`.
It uses three fresh JVM forks, eight passes per fork, the cleanly-loading corpus shuffled with seed 42,
a fresh loader per pass, and `-Xms1g -Xmx1g -XX:+UseParallelGC`. Each pass reports define time and
current-thread allocated bytes. The last loader stays reachable for retained-memory measurements.

Select `-Ppreload.mode=off|empty|on|incomplete|probe`:

- `off` launches the worker without the test agent; `empty` enables dispatch with an empty registry.
- `on` uses the production enable API and transformer with the design's 19-key index.
- `incomplete` installs dispatch and a benchmark-source copy of initial-definition routing without
  preloading. `probe` installs the same copy with preloading. Both use the production decider and
  patcher. The copy times incomplete decisions and records failed preload contexts; it has no retained
  per-loader map. `on` is the wall-time reference, since probes themselves add overhead.

Compare resource delays with `-Ppreload.delayMicros=0|50|200`. Only resource lookup is delayed;
`URLClassLoader.findClass` keeps its normal internal bytecode path. Normal-path defines should remain
flat, while incomplete decisions scale with resource delay. `LockSupport.parkNanos` is approximate,
so treat the delay as a workload setting rather than a calibrated clock.

Use `-Ppreload.omit=reactor-core` (or another jar-name substring) with `probe` to leave optional
dependencies out of the measured loaders. The clean class list still comes from the full corpus.
The output reports failed preloads, their incomplete-decision time, and how many affected classes
ultimately loaded. This measures the proposed failed-preload shortcut without adopting it.

For retained summaries, add `-Ppreload.histogram=true` in `incomplete` mode. The harness runs
`jcmd GC.class_histogram` after collection and writes `build/preload-benchmark/*.histogram.txt`.
Look for `FieldInjectDecider$ResolvedType` and `ClassInfoCache$SharedInfo` to inspect occupancy of
the 4096-slot summary cache. Histogram counts include the shared unknown summary.

Use `-Ppreload.startupOnly=true` with `off`, `empty`, and `on` for fresh-process enable cost without
a preceding corpus scan. The `startup` line measures enable itself; the parent `fork` line includes
JVM startup and process exit. Normal corpus runs also report enable cost after baseline corpus loading.
Use a profiler if finer attribution of glue injection, retransformation, or warmup is needed.

For a quick harness check, use `-Ppreload.forks=1 -Ppreload.passes=1`. For comparisons, retain the
default forks/passes and compare medians on an otherwise idle machine. The benchmark never runs as
part of `check` and adds no measurement flags or counters to production classes.

## Accessor shape and volatile fields

Build `./gradlew :field-inject:jmhJar`, then run the jar with `AccessorShapeBenchmark`.
Its generated classes use the production patcher; benchmark-only visitors replace switches with
compare chains or remove `volatile`. Both getter and putter call generated accessors directly through
an interface with the same signatures, without a reflection bridge. Setup checks every round-trip.
For a functional check without timed loops, run
`java -cp field-inject/build/libs/field-inject-<version>-jmh.jar datadog.instrument.fieldinject.AccessorShapeBenchmark`.

Compare `shape=switch,chain`, `stores=1,2,4`, `types=1,8`, `path=first,miss`, and
`fallback=weak,super`. `path=last` is also accepted to probe the last declared case.
Run the same parameters with JMH's `-jvmArgsAppend -Xint`,
`-jvmArgsAppend -XX:TieredStopAtLevel=1`, and normal C2. Keep separate result files with `-rf json -rff`.
For field visibility cost, use `-p shape=switch -p stores=1 -p types=1 -p path=first`
`-p fallback=weak -p volatileFields=true,false` with normal C2. Plain fields are a measurement
alternative only; production fields stay volatile.

The user cleared timed runs on 2026-12-22. Current results are recorded in
[the measurement report](benchmarks/2026-12-22-results.md). Earlier short harness-validation runs
are excluded from those results. The completed comparison retains `lookupswitch`; see the report for C1 tradeoffs and the focused C2 repeat.
