# Field injection with preloaded hierarchies: progress summary

Status as of 2026-12-22, branch `mcculls/field-inject-preload-claude` (from `main` at `2c4b11a`).

## What this branch does

Field injection adds `ObjectStore` fields and accessors directly to classes as they are defined, so
store lookups for those classes avoid the weak-map fallback. To decide what a class needs, the
transformer has to know what its superclass and interfaces already have.

`class-inject` gets that information by patching `ClassLoader.defineClass` with a boot-level hook.
Before a class is defined, the hook loads its superclass and direct interfaces, so parents are
always defined (and transformed) before their children. It then hands the result to the class's
transformers on the same thread. When that isn't possible (a parent fails to load, a cycle, a
define that bypasses the hook), the transformer falls back to an "incomplete" path. That path reads
parent class files as resources, and injects in a self-contained "detached" form that never relies
on the parent's accessors.

## Commits

| Commit | Change |
|---|---|
| `922ec70` | Boot define-hook glue in `class-inject` |
| `4b6b1cb` | `ClassPreloader` and the `ClassLoader.defineClass` patch |
| `f540b51` | Preload superclass and interfaces before definition; per-thread `ClassDefinitionContext` |
| `79c7bfb` | Preload ordering check over a Spring/Reactor/Jackson/Tomcat/HttpClient corpus |
| `51717d0` | `InjectableStores` registry (key types → packed store ids, `Serializable` ordinal) |
| `8c54ce4` | `InjectionState` applicability and coverage for loaded classes |
| `3fbfe59` | `FieldInjectDecider`: decisions from loaded parents, or from parent class files when incomplete |
| `2ffeb0b` | `FieldInjectTransformer` wiring; `enableFieldInjection(inst, stores, ignore)` |
| `77888ba` | `FieldInjectPatch`: fields, accessors (`lookupswitch` on store id) and marker interface |
| `e1191eb` | Keep the default `serialVersionUID` of serializable classes (copied ASM `SerialVersionUIDAdder`) |
| `e60d181` | Review fix: don't retry a failed parent preload at every level of a hierarchy |
| `de92dd2` | Keep the failed-preload memo until the parent itself preloads |

## How it works

- **Ordering.** The hook preloads parents inside `defineClass`, so the parents' transformers run
  first. The per-thread context it pushes holds no `ClassLoader` or `Class` references. Transformers
  take it by loader key id and class name, from a ring of 4 pending entries.
- **Decisions.**
  - On the complete path, `FieldInjectDecider` works from the real parent classes. Coverage of
    parents is memoised in a `ClassValue`.
  - On the incomplete path it walks parent class files. Each parent is summarised once, in a
    4096-entry `ClassInfoCache` per loader.
  - A class declares a store when one of its key types applies and no parent already covers it. It
    delegates to `super` when its superclass has coverage.
- **Generated members.**
  - Fields are `private volatile transient synthetic Object __datadogStore$<n>`.
  - Accessors are `public synthetic`. They switch on the declared store ids only. The default case
    goes to `super`, or, at the root of a chain, to the dispatch class's weak store.
  - The class gets the `KeyWithValue` marker, or `KeyWithValue$Detached` on the incomplete path.
- **Redefine and retransform.** These reuse the marker the class already has. The marker also
  tells redefine which way the layout was originally decided.
- **Serialization.** Unless the class declares its own UID, the default `serialVersionUID` is
  computed from the original bytes and added explicitly, so injected fields don't change it. Enums
  and records are skipped.
- **Safety.** The hook and transformer swallow every failure: a class is either injected
  correctly or left alone. Field injection only turns on when there are key types, and its setup
  can't undo the existing dispatch redirect.

## Decisions taken during implementation

Recorded as rulings while implementing; each includes what it costs if wrong.

- **Hook glue:** the hook is linked ahead of time with one dummy call, so first linkage never
  happens inside `defineClass`. Cost: the observer sees one extra call with a null loader.
- **Cycles and self-supertypes:** a class already in progress on the thread, or naming itself as
  its superclass, gets an incomplete context without preloading or a listener call. Cost: none,
  since those defines always fail.
- **Eligibility order:** cheap eligibility checks run before parent class files are read; the
  ignore predicate is applied only once there are stores to declare. Cost: wasted walks for ignored
  classes (see deferred minors).
- **Local vs boot dispatch:** boot eligibility for local dispatch is based on
  `FieldInjector.class.getClassLoader()`, and the marker always matches the selected dispatch copy.
  Cost: only matters if `KeyWithValue` were loaded by a different loader than `FieldInjector`.
- **Setup order:** field-injection setup runs after the dispatch redirect, in its own `try`. Cost:
  none.
- **Warm-up:** best-effort warm-up of the decider and patch, including the `serialVersionUID`
  digest (`SHA-1`), so the first real transform is not cold. Cost: a slow first transform if it
  fails.
- **Copied ASM class:** `SerialVersionUIDAdder` is copied from asm-commons 9.11.1, with its SHA-1
  verified. It differs only in the package, visibility and a null-name guard. A SpotBugs exclude
  file covers just that class. Cost: a small build-config file.
- **Test agent:** the test agent manifest now allows `Can-Redefine-Classes`. Cost: test setup only.
- **Anonymous classes:** the null-name guard stays, but JDK 8u514 never delivers such classes to
  the transformer, so its test can't show the guard works. Cost: a broken guard could go unnoticed
  on a JDK 8 build that does deliver them.
- **Failed-preload memo:** each thread remembers up to 8 parents whose preload failed, keyed by
  loader key id and name. It is only used to skip preloading again; it never changes a decision.
  An entry is forgotten once that class preloads its own parents. Cost of a stale entry: one define
  takes the incomplete path.
- **Accessor shape:** `lookupswitch` is kept (see benchmarks).

## Final review

A fresh reviewer found no critical issues. Its one important finding was that a failed parent
preload was retried at every level of a hierarchy, about 2^k lookups at depth k. That is fixed in
`e60d181` and `de92dd2`, with tests in `PreloadOrderingTest`. The remaining minor findings are
listed under next steps.

## Benchmark results

JDK 17, arm64, 10 cores, on a shared machine (load average 2–10), so gaps under about 5% are noise.
The corpus is 10,040 classes from Spring 7, Reactor, Jackson, Tomcat and HttpClient, shuffled
and defined through fresh loaders. Times are ms per pass; warm runs use 3 forks × 8 passes.

### Define time

| Scenario | Agent off | Agent on | Incomplete path only |
|---|---|---|---|
| Full corpus, warm | 739 | 804 | 892 |
| Full corpus, cold first pass (10 forks) | 751 | 947 | 1201 |
| `reactive-streams` missing, warm | 802 | 1873 → **~1500** | 999 |

Allocation per pass on the full corpus is 0.18 GB (off), 0.30 GB (on) and 0.41 GB (incomplete
only).

### Missing jar (700 classes whose parents can't load)

None of the 700 defines succeed in any mode. Their incomplete-path walk costs only about 5 ms per
pass, so the cost lies in the repeated failed `loadClass` calls. Each one throws exceptions
through the whole delegation chain, with deep stacks under nested defines.

| Memo behaviour | Agent on, ms per pass | Allocation per pass |
|---|---|---|
| No memo (before `e60d181`) | 2646 | 2.10 GB |
| Memo cleared after any successful preload (`e60d181`) | 1873 | 1.34 GB |
| Memo kept until the parent preloads (`de92dd2`) | ~1500 | 0.91 GB |

### Slow resource lookups (OSGi-style loader)

| Delay per lookup | 0 µs | 50 µs | 200 µs |
|---|---|---|---|
| Agent on | 807 | 815 | 810 |
| Incomplete path only | 897 | 1013 | 1345 |

The normal path stays flat, while the incomplete path grows with the delay, as expected.

### Enable cost (fresh JVM, 10 forks)

| Variant | Time |
|---|---|
| One-argument `enableFieldInjection` | 17.1 ms |
| With 19 key types | 28.2 ms |
| Class injection only | 1.7 ms |
| Class injection plus preloading enabled | 16.6 ms |

Most of the startup cost comes from enabling preloading (patching `ClassLoader`); that step has not
been broken down further.

### Accessor dispatch: `lookupswitch` vs if/else chain

Ratio of `lookupswitch` time to if/else time (below 1 means `lookupswitch` is faster), over 1, 2
and 4 stores; hit, miss and put; mono- and megamorphic call sites.

| Compiler | Geomean | Notes |
|---|---|---|
| C2 | 0.91 | Tied at 1 store; if/else 10–35% slower at 2–4 stores |
| C1 | 1.00 | No difference |
| Interpreter | 0.93 | `lookupswitch` 5–15% faster, more so with more stores |

`volatile` vs plain fields on the C2 hit path costs about 0.5 ns per get (1.25 vs 0.77 ns) and
nothing measurable per put. This is for the record only; plain fields remain rejected.

## Next steps

1. **Enable cost.** About 15 ms of the 17–28 ms startup goes to enabling preloading. Profile it and look for a cheaper way to install the hook, or defer
   it.
2. **Missing-jar overhead.** The agent-on pass is still about 1.9× agent-off when a jar is missing.
   Options:
   - Cache failed lookups per loader rather than per thread.
   - Avoid the exception cost, e.g. check `findLoadedClass` or resource presence before
     `loadClass`.
   - Mark such contexts "preload failed" so the transformer skips injection entirely; the
     benchmark shows those defines never succeed.
3. **Pending-context ring.** Another agent that loads classes lazily inside its transformer can
   push our context out of the 4-entry ring, sending the class down the incomplete path. Raise
   `MAX_PENDING` to 8–16.
4. **Ignore predicate.** Apply it before walking parent class files on the incomplete path, not
   after.
5. **Warm-up.** Make it independent of the first key type, which may be ignored.
6. **Foreign listener.** A different `ClassDefinitionListener` already installed silently turns
   injection off. Surface it: `enableClassPreloading` could return whether ours is active.
7. **Multiple library copies.** Make the `ClassLoader.defineClass` patch safe to apply from more
   than one copy of the library.
8. **Tests.**
   - Check `serialVersionUID` across the whole corpus.
   - Add a concurrency test where defines really overlap on one loader.
9. **Spec ideas still to measure.**
   - A guarded `super` default for detached classes.
   - How many corpus classes take the detached path.
10. **Not covered here.**
    - Behaviour under a SecurityManager or OSGi.
    - Class-loader key-id churn above about 700 loaders (behaviour from before this branch).
