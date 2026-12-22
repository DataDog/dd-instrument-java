# Field-inject: preload class hierarchies before definition

Status: draft for review (2026-12-21). The measurements quoted here come from a throwaway prototype
("the spike") that is not part of the repository; this document and its implementation plan
(`2026-12-21-field-inject-preload-hierarchy.md`, same directory) carry everything needed to build and
re-measure the design. The corpus and harness are described under "Measurement corpus and harness".

## Intent

Field injection adds fields and accessors for `ObjectStore`s directly to key classes. Two facts make it
hard to decide where to inject:

- a class can only receive fields when it is first defined (retransformation can't change its layout);
- for a key type `K`, the field must go in the *top-most* class of a linear superclass chain that is
  assignable to `K` and that doesn't already have field coverage for that store.

When the transformer sees class `C`, the JVM hasn't resolved `C`'s superclass or interfaces yet — the
`ClassFileLoadHook` runs before super resolution. So today we would have to work out the hierarchy from
class-file resources (or cached parsed outlines) and *predict* what each superclass received. In the
spike's corpus 24% of subclasses (765/3,160) arrive before their superclass.

This step patches `java.lang.ClassLoader` so that, while field injection is enabled, a class's superclass
and interfaces are loaded before the class itself is defined. The hook can then ask the real,
already-loaded parent `Class` objects what they *actually* received, and hand the decision to the
transformer. That removes resource lookups from
the normal path, removes prediction, and makes pre-agent classes, exclusions and failed injections fall
out of one calculation.

## Goals

- Superclasses are defined (and transformed) before their subclasses, for every define that goes through
  `ClassLoader.defineClass`.
- The field-injection decision for `C` uses the actual injection state of `C`'s loaded superclass and the
  applicability of its loaded parents — never class-file resources on the normal path.
- Per-class injection state is compact, tied to the `Class` (unloads with it), and records what actually
  happened, not what was predicted.
- Preloading is part of enabling field injection and works whether or not the bootstrap dispatch
  initialises (i.e. also with local dispatch).
- Keep the door open for class-match to reuse the definition hook (a listener seeing the class's
  name, access flags and real parents).
- Generate the injected fields and accessors (increment 4), including `serialVersionUID` preservation.
- Replace dd-trace-java's `PreloadHierarchy` / `DefineClassInstrumentation` approach.

## Non-goals

- A general matching framework or retained `ClassOutline`s.
- Covering defines that don't go through `ClassLoader.defineClass` (boot loader, `Lookup.defineClass`,
  proxies, hidden classes) with ordering guarantees — they get an explicit "incomplete" path instead.
- Collecting and generating the build-time store index. This design takes the index as a supplied
  `Map<String, Set<String>>` and is complete against that API; producing the map (e.g. from
  dd-trace-java's instrumentations at build time) is a separate design and the remaining step before
  end-to-end integration. Until then, tests and callers supply the map by hand.

## Anti-goals (failure even if it "works")

- Loading classes from inside the transformer. JPLIS doesn't re-enter transformers on the same thread, so
  those classes are silently never transformed (spike: transform-time loading saw only 8,466 of 10,040
  defines and made wrong decisions).
- Treating "assignable to a key type" as "received a field".
- Blocking or failing a class definition because of our hook. Any problem in the hook is swallowed; the
  JVM reports the real error moments later.
- Retaining bytecode, headers or outlines beyond the current definition (leftover context entries are
  bounded and hold only strings and small bitsets; the incomplete path's cache holds resolved
  applicability summaries, not headers).

## Constraints

- Java 8 through current JDKs (an earlier probe of the `ClassLoader` patch covered 8/11/17/21/25; the spike's cost
  numbers are 17/21/25 only because its corpus is Spring 7).
- Code inside `ClassLoader` can only see boot classes → a small boot-visible bridge is required.
- Must not depend on the bootstrap dispatch having initialised.
- The stores to inject are collected at build time (so they can be optimised) and are fixed when field
  injection is enabled. There are no late additions: a runtime `ObjectStore.of` for a store that isn't in
  the index simply uses the weak store (its id matches no injected accessor). Indexed stores get the same
  packed id at runtime, since ids derive from the key/value names. A key type that is already loaded can
  never gain fields itself; only its subclasses defined later can. The stores are supplied at enable
  time as a `Map<String, Set<String>>` from key type name to its value type names; a key type can have
  several stores with different value types, and duplicate pairs can't be expressed. Key and value
  names are in `Class.getName()` form (dotted, `$` for nested classes) — the same strings
  `ObjectStore.of` receives — because `ObjectStoreIds` numbers the literal strings: an internal name
  (`java/lang/Runnable`) would pack a different id, match no accessor and silently fall back to the
  weak store. Names aren't normalised or checked. How the build-time data is collected and generated is out of scope here (see
  Non-goals).
- A transformer running *after* ours that changes a superclass is out of contract (it would break far
  more than field injection); only earlier transformers are guarded against. Likewise, transformers after
  ours must keep our injected members: replay assumes a class that directly implements `KeyWithValue` (or
  `KeyWithValue$Detached`)
  still has the fields we added (stripping both marker and fields stays consistent; stripping only the
  fields is out of contract). Our transformer is non-retransformable, so it runs before every
  retransform-capable transformer (all of dd-trace-java's ByteBuddy instrumentation counts as "later"). A
  later transformer that *adds* a key-type interface to an injected class makes replay over-claim a
  store it has no field for; that's safe (subclasses fall back to the weak store via the accessor
  chain), and redefinition doesn't use replay (§3), so it still reproduces the original layout.
- Startup cost is scrutinised at the ~1 ms level.
- Visibility of the selected `KeyWithValue`/dispatch types from injected classes is the caller's contract
  (e.g. dd-trace-java's boot class path + `ClassLoader` break-through). field-inject has no visibility
  checks or settings; callers that can't guarantee it shouldn't call `enableFieldInjection`.

## Approaches considered

All measured on 10,040 cleanly-loading classes (Spring 7, Tomcat, Jackson, Reactor, httpclient5 and
transitive deps), shuffled, fresh loader per pass, 3 forks × 8 passes, JDK 17/21/25. Baseline (no agent)
≈ 750–850 ms per pass.

### Measurement corpus and harness

- **Corpus:** the runtime closure (transitive dependencies, not just the named jars) of
  `org.springframework:spring-webmvc:7.0.10`, `org.springframework:spring-webflux:7.0.10`,
  `org.springframework:spring-context:7.0.10`, `com.fasterxml.jackson.core:jackson-databind:2.23.0`,
  `io.projectreactor:reactor-core:3.8.8`, `org.apache.tomcat.embed:tomcat-embed-core:11.0.27` and
  `org.apache.httpcomponents.client5:httpclient5:5.6.5`, copied into one directory. The transitive
  closure matters: class-match's existing `sampleBytecode` configuration is non-transitive, and with it
  far fewer classes load (missing parents), which weakens ordering and decision checks.
- **Class list:** every `.class` entry in those jars, excluding `META-INF/`, `module-info` and
  `package-info`, de-duplicated by name, sorted and then shuffled with `new Random(42)`.
- **"Cleanly loading":** a first pass without the agent records which names `Class.forName(name,
  false, loader)` loads without throwing; that list (10,040 classes) is the corpus for every
  measured pass. Tests may instead load every name and only assert on those that load.
- **Pass:** a fresh `URLClassLoader` over the jars, parent = the platform loader, calling
  `Class.forName(name, false, loader)` for each name in shuffled order; time with `System.nanoTime()`
  and per-thread allocation with `com.sun.management.ThreadMXBean.getCurrentThreadAllocatedBytes()`.
  Retained memory: keep the last loader reachable, `System.gc()` a few times, then
  `jcmd <pid> GC.class_histogram`. JVM flags: `-Xms1g -Xmx1g -XX:+UseParallelGC`.
- **Ordering check:** the agent records each transformed class; a class transformed before a superclass
  or interface that is also in the corpus is an inversion.
- **Key types** used for decision and cost measurements (one store each), a mix of classes and
  interfaces, JDK and library:
  `java.lang.Runnable`, `java.util.concurrent.Future`, `java.lang.AutoCloseable`,
  `java.util.AbstractMap`, `java.lang.Thread`, `jakarta.servlet.ServletRequest`,
  `jakarta.servlet.http.HttpServletResponse`, `org.apache.catalina.connector.Request`,
  `org.reactivestreams.Subscriber`, `reactor.core.publisher.Mono`, `reactor.core.publisher.Flux`,
  `com.fasterxml.jackson.core.JsonParser`, `com.fasterxml.jackson.databind.JsonDeserializer`,
  `org.springframework.beans.factory.BeanFactory`,
  `org.springframework.context.support.AbstractApplicationContext`,
  `org.springframework.web.servlet.HandlerAdapter`, `org.springframework.web.server.WebFilter`,
  `org.apache.hc.core5.http.HttpRequest`, `org.apache.hc.core5.http.message.BasicHttpRequest`.

How the transformer learns about the hierarchy:

| approach | transformer ms / 10k | cold Δ | retained | verdict |
|---|---|---|---|---|
| no hook, parse class-file resources (dd-trace-java style) | 54–60 | +155–256 ms | +4.7 MB | correct but slowest; still predicts |
| no hook, `Class.forName` supers inside transformer | 125–149 | — | — | **wrong**: skipped transforms |
| hook preloads super only | — | — | — | **wrong**: 809 interfaces untransformed |
| hook preloads super + interfaces, transformer re-resolves via `Class.forName` | 16–18 | +74–95 ms | +1.5 MB | correct |
| hook preloads, per-loader name map of results | 11–12 | +58–85 ms | +1.6 MB | correct, more state |
| **hook preloads, same-thread handoff of header + parent `Class`es** | **3–5** | **+63–84 ms** | **+1.5 MB** | **chosen** |

How a class's injection result reaches its record (all agreed on every decision):

| approach | cost / 10k (warm / cold) | leftover state | notes |
|---|---|---|---|
| **marker (`KeyWithValue`) + replay the decision** | **0.11 / 0.3 ms** | **none** | **chosen**: inputs are fixed at enable time, so replay is exact |
| weak per-loader side map, drained lazily | 0.55 / 1.9 ms | ~86% of injected classes (~140 B each, est.) | leaf classes are never drained |
| definition context published on `defineClass` exit | 0.7 / 3 ms (timer-inflated) | none | needs exit advice (try/finally) in `ClassLoader`; revisit if class-match needs byte-derived parent facts |

The differences between record strategies are within wall-clock noise; the choice is semantic.

How per-class state is laid out in `ClassValue`s (same corpus, 3 forks × 8 passes; identical decisions;
retained = attributable heap-histogram classes — `ClassValue` and `WeakHashMap` entries/tables, `long[]`,
records — median of 3 forks, per 10k defines; lookup time timed around the summary/coverage lookups per
10k defines, warm median incl. timer overhead):

| layout | state entries | retained vs combined 17 / 21 / 25 | lookup µs 17 / 21 / 25 |
|---|---|---|---|
| **combined: one `{applicable, coverage}` record per class** | **— (2,528 total)** | **—** | **3,875 / 3,870 / 3,703** |
| `TypeSummary` + `{coverage, declared}` state, fetched for every superclass | 1,096 | +92 / +93 / +83 KB | 4,385 / 4,382 / 3,687 |
| `TypeSummary` + coverage-only `long[]` | 1,096 | +88 / +88 / +79 KB | 4,440 / 4,249 / 3,711 |
| `TypeSummary` + coverage-only, skip in the decider only | 162 | +10 / +11 / +9 KB | 4,267 / 4,146 / 3,562 |
| `TypeSummary` + coverage-only + short-circuit when applicability has no key bits | 133 | +7.5 / +7.6 / +6.4 KB | 4,158 / 4,137 / 3,579 |

Chosen: **combined** — one field-inject-internal `ClassValue` record `{applicable, coverage}` (§4). It
is the cheapest layout (6–8 KB and 0.3–0.5 ms per 10k defines less than the best split layout on 17/21,
equal on 25). The split layouts existed only so a class-match `TypeSummary` could be reused by hierarchy
matchers; that reuse was dropped (§7): class-level matching will need a richer, member-aware summary,
not a plain hierarchy bitset. Among split layouts, coverage-only with the short-circuit was best (88%
fewer state entries). The dominant per-class cost is the same in every
layout: the first `ClassValue` on a class creates its `ClassValueMap` (a `WeakHashMap` subclass on
17/21/25), its 32-slot `Entry[]` cache and the map's table (~288 B, ~730 KB here); each further
`ClassValue` adds a `ClassValue$Entry` plus its `WeakHashMap$Entry` (72 B on 17/21, 64 B on 25). Only parents get entries at all (~2,250 of 10,040
classes per pass): a leaf's summary is never computed.

Re-checking the hook's header in the transformer: re-parsing costs ~0.5 µs/class (hot cache); a ranged
`Arrays.equals` ~0.17 µs on 9+ but ~1.2 µs as a JDK 8 loop. Neither is needed — see "hint and verify".

## Design

### 1. Lifecycle (`FieldInjector.enableFieldInjection`)

- API: `public static void enableFieldInjection(Instrumentation inst, Map<String, Set<String>> stores,
  Predicate<String> ignoredTypes)` — key type name → value type names, both in `Class.getName()` form
  (see Constraints). At enable, build the immutable
  registry's internal representation directly from the map in two passes — count non-empty keys and sum
  the sets' sizes, then allocate exactly and fill the trie, `int` arrays and packed ids — with no
  defensive copy or intermediate collections; the caller's map and sets are not retained, so later
  mutations to them have no effect.
  The map shape already groups stores by key type (as the registry's ordinals need) and makes duplicate
  pairs unrepresentable; distinct pairs always get distinct packed ids (`ObjectStoreIds` numbers each
  type name once per JVM), so accessor switch keys are unique by construction. (Type ids are 16-bit by
  design, so this holds for up to ~32k distinct type names per JVM — far beyond any real store index.
  That ceiling is a deliberate trade for one allocation-free `int` id; it is not an open issue, and no
  wraparound handling or exhaustion behaviour is planned.) Callers shouldn't include
  a key with an empty set; the snapshot skips one anyway. Iteration order only needs to be stable within
  a run (ordinals are fixed once at enable). The predicate, unlike the map, receives
  internal class names and must be deterministic, thread-safe and must not load classes. Callers are
  expected to ignore generated proxies. The existing one-argument overload delegates with an empty
  map and a predicate that always returns `false`.
- If the set of stores to inject is empty, don't install preloading at all (it costs ~60–80 ms per 10k
  classes for nothing).
- The first successful `enableFieldInjection` wins; later calls return immediately, whatever their
  map or predicate. Field injection is installed only after the `ObjectStore` dispatch redirect has
  succeeded (without it no store call reaches an accessor); if the redirect fails nothing is installed
  and a later call may retry. A field-injection failure after a successful redirect leaves the dispatch
  in place.
- "Uninstall" means rolling back a partially failed enable (as `DispatchTransformer` is removed today);
  there is no runtime disable.
- Install preloading as its own step, tracked separately from dispatch selection: bootstrap-dispatch
  failure still installs preloading (with local dispatch).
- Order: dispatch selection → register the field-injection transformer →
  `ClassPreloader.enableClassPreloading(inst, listener)`. The listener is passed in and stored before the
  hook goes live, so there is never a hook without one. Classes defined before preloading is live take
  the incomplete path (still injected); if preloading can't be enabled, the transformer is already there
  and every class takes the incomplete path.
- Inject a small boot-visible bridge (independent of `ObjectStoreDispatch`) via `ClassInjector`. If class
  injection is unavailable, run without preloading (a bridge-only jar via
  `appendToBootstrapClassLoaderSearch` is a possible later fallback; not in this plan).
- The observer entry point, `ClassPreloader.beforeDefine`, lives in the agent's loader and is installed
  into the bridge after its code path has been warmed (otherwise the observer's own class loading
  re-enters it). `ClassPreloader` owns both lifecycle and observation; its `DefineClassPatch` is a static
  nested ASM visitor.
- Retransform `java.lang.ClassLoader` with a retransformation-capable transformer that stays registered
  (same cheap filter as `DispatchTransformer`), so a later retransform of `ClassLoader` by anyone keeps
  the patch. If that fails, run
  without preloading: decisions take the incomplete path (applicability from class files; injected classes
  are marked `KeyWithValue$Detached`), never assume ordering.

### 2. The `ClassLoader` patch

Patch both:

- `defineClass(String, byte[], int, int, ProtectionDomain)`
- `defineClass(String, ByteBuffer, ProtectionDomain)` — **direct buffers only**; heap buffers are
  forwarded by the JDK to the byte[] overload and must not be processed twice. Direct buffers are parsed
  from a temporary copy of a duplicate (a `ClassFile` buffer API can wait for evidence it matters).

On entry, the bridge calls `ClassPreloader.beforeDefine` with the loader and the bytes only — not the
`name` argument of `defineClass` (it may be `null`; the header's class name is authoritative, and a
mismatch makes the JVM reject the define anyway). The bridge's own methods wrap their whole body
(direct-buffer copy, indy call) in a catch-all handler that just returns, so nothing escapes `defineClass`
even before the observer method's own `try`. That method:

1. checks the magic number, then `ClassFile.header(bytes, offset)`;
2. guards against recursion with a per-thread stack of active (loader identity, class name) frames,
   checked by a small array scan (`==` on the loader, `equals` on the name; depth follows hierarchy
   nesting, so no hash set or pair-key allocation) — *not* a blanket thread-local flag, which would block
   the legitimate recursive preloading of grand-parents — and skips `java/lang/Object` and a superclass
   equal to the class itself. Active frames hold the real loader, not its key id (a missed match here
   could recurse; frames are popped in `finally` with the slot cleared, so nothing is retained). The
   same active frames also guard the incomplete path's resource walk (§4): "in progress on this thread"
   means the same thing for a hook preload and a class-file walk;
3. calls `loader.loadClass` for the superclass, then each direct interface, keeping the returned `Class`
   objects (their own hooks recursively order the rest of the hierarchy);
4. only if every parent preloaded, calls the `ClassDefinitionListener` passed to `enableClassPreloading`
   with (loader, access flags, internal class name, parent `Class`es) — plain inputs, so class-inject's
   public API exposes no class-match type (`ClassFile.header` is used internally) — in the hook, outside any transformer, so it may use the real
   parents freely; the listener never sees partial parents. Either way it pushes a definition
   context `{loader key id, class name, super name, interface names, listener payload, complete}` onto a small per-thread bounded stack.
   A failed preload (or a listener that throws) still pushes a context, with a `null` payload and
   `complete == false`, so the transformer's `take()` matches it and can't consume an older stale entry
   for the same class; the transformer then takes the incomplete path. The context is pushed
   (depth ~4, oldest overwritten) — *after* the preloads, so nested defines during preloading can't
   clobber it. One thread-local holder carries both per-thread stacks (two `ThreadLocal` lookups per
   define — one in the hook, one in the transformer's `take()` — instead of three with separate holders); they stay logically separate — active frames follow nesting depth, pending contexts keep
   their fixed bound. The context holds **no `ClassLoader` or `Class` references**: the loader is identified by
   `ClassLoaderIndex.getClassLoaderKeyId` (unique per loader without pinning it), the names are plain
   strings copied from the parsed header, and field-inject's payload is one small bitset and a few flags. A stale entry therefore can't keep a
   loader alive, and no weak references are needed;
5. swallows any `Throwable` (marking the context incomplete) — failed preloads are never cached as
   definitive negatives.

The observer skips only boot defines (`loader == null`). It does **not** skip its own loader: with a plain
`-javaagent` that is the application loader. Re-entry from the observer's own class loading is covered
by warming its path before install plus the recursion guard.

There is no exit hook. `take()` searches the stack top-down for the entry matching the class name and
loader; on a match it pops that entry and everything above it (stale); with no match it leaves the stack
alone, so a define that bypassed the hook (or a nested define inside *another* agent's transformer —
whose JPLIS guard doesn't stop ours from running) can't drop an outer class's pending context. A stale
entry (a define that failed before reaching the transformer, e.g. in `preDefineClass`) sits below later
entries and is never popped by a match above it; it stays until overwritten when the stack fills — at
most 4 per thread, and it holds no loader or `Class` references.

Defines nested inside an active transformer callback: JPLIS's re-entrancy guard skips *all* of an
agent's transformers for a class loaded while one of them is running on the same thread (in
dd-trace-java we share an agent with its transformers). Our hook still runs and preloads that class's
parents, which are not transformed either. This degrades safely: those classes get no marker, so their
declared stores are ∅ (true), subclasses inject the fields themselves, and the unused entries stay on the
stack, bounded, until overwritten.

Our own transformer must not load classes either: it never uses `COMPUTE_FRAMES` (accessor frames are
written by hand, none below class-file version 50), and its whole path — decision, injection, ASM,
`MessageDigest` for `serialVersionUID` — is warmed at enable.

On JDK 8, VM-anonymous classes (lambdas, `LambdaForm`s) reach the class-file-load hook with a null class
name; the transformer ignores them. On 11+ lambdas don't reach it at all.

No global "recently checked" name cache (as in dd-trace-java's `PreloadHierarchy`): name-only caching
can't establish ordering across different loaders.

### 3. Deciding in the transformer: hint and verify

- The decision for a class with a context is computed in the hook by `FieldInjectDecider`, field-inject's
  listener, from the real loaded parents and carried as the context's payload. The transformer takes the matching context
  (same loader key id and class name); if there is none, the class is on the incomplete path.
- The hook's header and parents are a **hint**. For the ~95% of classes where the hint shows nothing to
  inject, return immediately — no re-parse, no comparison. If an earlier transformer added a key interface
  the hint missed, we merely under-inject (safe: the class's state is later computed from the real
  `Class`, so subclasses still see true applicability).
- For classes we are about to inject, the `ClassReader` created for the rewrite is the **authority**: its
  `getSuperName()`/`getInterfaces()` come free from its constructor's constant-pool scan. If they differ
  from what was preloaded, don't inject (return the bytes unchanged). This closes the one
  dangerous case — a rewritten superclass making an accessor's `super` delegation fail with
  `NoSuchMethodError`.
- Nothing is committed at transform time; the result is reproduced (replay, chosen by the class's marker)
  when the class's `InjectionState` is first computed (§4).
- The field-injection transformer is registered non-retransformable, so the JVM's cached bytes for
  retransformation already contain our fields and we are never called on retransform. Only
  redefinition (`classBeingRedefined != null`) reaches us. A class listing `KeyWithValue$Detached`
  is re-decided with the incomplete formula (class-file walk, inherited coverage ∅); one listing
  `KeyWithValue` is re-decided from the redefine's *input* bytes with the class's real superclass and only
  those real interfaces whose names appear in the input header (interfaces added by later transformers
  are left out) (same formula and eligibility rules as at definition). Those
  bytes reach us before any later transformer, exactly as on first definition, so the decision matches
  the original layout even if a later transformer added an interface (which would make replay
  over-claim). Verification on redefine checks only the superclass.

### 4. Per-class state

| information | lifetime |
|---|---|
| bytecode | current callback only (temporary copy for direct buffers) |
| `ClassHeader` | parsed in the hook; only its class, super and interface names are kept, in the context, for the current definition attempt |
| `ClassOutline` | not retained; parse on demand from transformer input if ever needed |
| injection state | one `ClassValue<InjectionState>` record `{applicable, coverage}` on the `Class`, computed lazily for parents of later defines (a leaf's is never needed) |
| incomplete-path parents | resolved applicability summaries (key bits + serializable/unknown), one shared `ClassInfoCache` scoped by loader key id |

`InjectionState` reasons with three concepts, but stores only applicability and coverage:

- **applicable** key types: own name ∪ superclass applicable ∪ interfaces' applicable;
- **inherited coverage**: the superclass's coverage (stores with a field at or above it);
- **declared**: stores this class actually received a field for;

Decision: `declared = eligible(applicable) − inherited coverage`; `coverage = inherited ∪ declared`.

`InjectionState` is one field-inject-internal record per class, `{long[] applicable, long[] coverage}`,
memoised in a single `ClassValue` owned by `FieldInjectDecider` (no separate type-summary `ClassValue`).
The decider owns applicability calculation, initial decisions and marker replay, using the same immutable
`InjectableStores` snapshot and eligibility rules. That snapshot is a pure store index — key-name trie, store ranges and
packed ids; it owns no class-state cache and no eligibility rules. The decider holds every eligibility
input: the caller's ignore predicate and the boot-visibility rule (a single `bootEligible` flag resolved once at
enable from the dispatch outcome, passed to its constructor) — plus the selected `KeyWithValue` copy's
name, from the same dispatch outcome, so marker checks compare against that copy's two names only. One decider instance is supplied to both
the field-injection transformer and the preloader's listener slot at enable time.
Declared isn't stored, nor computed during replay: only coverage has a consumer after definition, and it
follows directly from the marker. A class that directly lists either marker has coverage
`storesForKeys(applicable)`; an unmarked class has its superclass's coverage. (For `KeyWithValue`:
`superCov ∪ (eligible(S) − superCov)` with `S = storesForKeys(applicable)`; `superCov ⊆ S` because the
class inherits every key its superclass is applicable to, and `eligible(S) = S` because eligibility is
deterministic and fixed at enable, so a class that got a marker passes it again. Detached gives
`∅ ∪ S = S`.) Declared stores are only reconstructed on demand for tests. Coverage is always a subset of the stores applicable to the class
(an ancestor's declared stores are for keys the class inherits), so a class without key bits has the shared empty coverage. Records share instances: one
`EMPTY` record, and a class that adds nothing to its superclass reuses the superclass's record (or its
arrays). The decider reads the superclass's cached coverage directly; an `InjectDecision` carries only
what the patcher needs — `{declared, delegateToSuper, detached, serializable}` — so only the declared
result is allocated and inherited coverage never leaves the decider.

Eligibility (a class is a candidate unless):

- it is an interface (never injected; interfaces only propagate applicability);
- it is a boot class, the key-accessor type couldn't be boot-injected (local dispatch), and the local
  `KeyWithValue` wasn't itself defined by the boot loader;
- its internal name matches the ignore `Predicate<String>` supplied by the setup code (deterministic,
  thread-safe, no class loading; callers ignore generated proxies, as dd-trace-java does).

All of these are available from the hint (name, access flags, loader) — no extra parsing on the fast path.
Eligibility means the same everywhere — at definition, on the incomplete path, in replay and in the
redefine re-decide. Whether a class is being defined or redefined is decided by transformer routing, not
eligibility: pre-agent classes never reach a decision, and with no marker replay gives them no declared
stores.

`java/io/Serializable` is tracked as one extra applicability bit, so the injection step knows when to
preserve the default `serialVersionUID` without querying the hierarchy again. On the incomplete path an
unreadable parent contributes nothing to key-type applicability (under-injecting is the safe direction)
but makes serializability *unknown*, which counts as serializable (preserving a UID is the safe
direction; on a non-serializable class the added `serialVersionUID` is simply unused).

- Two compact ordinal spaces: key-type ordinals for applicability, store ordinals for coverage (a key
  type can have several stores). Never index bitsets with packed `ObjectStore` ids. Store ordinals are
  assigned grouped by key ordinal, so each key's stores are a contiguous range: the registry is the
  key-name `ClassNameTrie`, an `int[] firstStore` (length keys + 1) and an `int[]` of packed store ids;
  the input entries are released after enable. Instances are shared
  where a class looks exactly like its superclass (or is empty) — most classes.
- Pre-agent classes and classes defined outside the hook get their state lazily from
  `getSuperclass()`/`getInterfaces()` — cheap, no class loading, no member reflection. They are
  "declared = ∅" (coverage = superclass coverage) unless they directly implement `KeyWithValue` or
  `KeyWithValue$Detached`, in which case their coverage is the stores for their applicability (marker
  replay).
- Layouts are fixed once published. The store registry is fixed at enable time, so applicability needs no
  versioning.

**Publishing results: closed set, marker + replay (decided).** No exit hook in `defineClass`. When a
class's `InjectionState` is first computed and the class directly implements a marker, its coverage is
`storesForKeys(applicable)` — what the decision formula (`eligible(applicable) − inherited coverage`)
plus inherited coverage always adds up to. Every input is fixed at enable time (store registry, ignore
predicate, boot rule, interface flag), so replay reproduces the decision — except that it may over-claim if a later transformer added a key-type interface
(safe). Redefinition doesn't use replay; it re-decides from its input bytes (§3). `computeValue` is deterministic and never
reads the definition context, so if several threads race to compute a class's state they agree, and it
doesn't matter which result `ClassValue` keeps. No "unknown" state is needed: the marker says whether
replay applies, and it is part of the class itself.

`KeyWithValue` and `KeyWithValue$Detached` here and below mean the copy matching the selected dispatch
(boot or local, §5); marker checks compare against those two names only.

Classes injected on the incomplete path (boot loader, `Lookup.defineClass`, anything without a matching
definition context) were decided with a different formula (inherited coverage ∅), so they list
`KeyWithValue$Detached` — an empty sub-interface of `KeyWithValue`, generated alongside it — instead of
`KeyWithValue`. Dispatch is unchanged (`instanceof KeyWithValue` holds for both). Replay looks at the
marker in the class's *own* `getInterfaces()` (a subclass that merely inherits one, e.g. one never
transformed, declares nothing). Both markers give the same coverage (`storesForKeys(applicable)`); the
marker matters for which formula produced the fields — `KeyWithValue` → `eligible(applicable) −
superclass coverage`, `KeyWithValue$Detached` → `eligible(applicable)` with coverage ∅ — which the
redefine re-decide (§3) and the tests' declared reconstruction use. Applicability from the real `Class`
always covers what the class-file walk saw, so detached replay can only over-claim, which is safe.
Nothing is stored outside the class, so a transform has no side effects: failed, retried or duplicate
defines can't corrupt any state. The one thing a side record would do better: a redefine of a detached
class re-runs the class-file walk, so if a parent's class file changed, vanished or appeared since definition
(an unreadable parent becoming readable can change both applicability and the unknown-serializability
`serialVersionUID`), that redefine could be rejected as a schema change (accepted).

Incomplete-path rules: applicability of parents that aren't loaded yet comes from class-file resources
(the defining loader's; for boot defines `ClassLoader.getSystemResourceAsStream`, not a boot-only lookup:
boot resource lookups can't see jars appended at runtime, while the system lookup still finds `-javaagent`
jars on the application class path — the plan's Task 7 records the reasoning).
What is memoised is each parent's fully resolved summary (key bits plus serializable-or-unknown), not
its `ClassHeader`, in one shared `ClassInfoCache` (capacity 4096) scoped by loader key id. A summary
resolved through an unreadable ancestor is cached with its conservative result (no key bits from that
ancestor, serializability unknown), keeping the walk bounded. Cycles in class-file resources (e.g.
A → B → A) are stopped by the recursion guard's per-thread active frames: the walk pushes
(loader, name) before reading a parent's class file and pops it in `finally`; a name already in progress
— from this walk or from a hook preload further up the thread — counts as unreadable, and the result
is cached like any other conservative summary (classes in a real cycle can't be defined anyway). Inherited coverage on this path is always ∅ — the transformer
can't tell whether a parent is loaded, and coverage is never predicted. The worst outcome is a duplicate field hidden by the subclass's, which the virtual
accessor keeps consistent.

**Idea — measure before adopting: skip the resource walk after a failed preload.** On the normal path
no class-file resources are read: parents are loaded with `loader.loadClass`, the same calls the JVM
makes moments later when resolving the superclass, so cost is independent of resource-lookup speed.
That matters for OSGi-style loaders, where `getResource` can be far slower than class loading (bundle
wiring, imports, `Bundle-ClassPath`). The remaining resource reads are the incomplete path, and one of
its sources is common there: a **failed preload** (optional imports, missing dependencies). A class
whose parent failed to preload almost always fails its own define, because the JVM asks the same loader
for the same parent — yet the transformer would still run the incomplete-path resource walk for it,
with slow lookups. Option: when a preload fails (or the recursion guard skips preloading, i.e. a
circular hierarchy that can't define either), push the context in a distinct *preload failed* state
alongside `complete`, and have the transformer skip the walk and not inject. If the define succeeds
after all (a transient failure, an unusual loader), the class just isn't injected and uses the weak
store — safe. Measure first (opt-in benchmark with an OSGi-style loader whose `getResource` is
artificially slow): how many defines hit a failed preload, how much incomplete-path walk time they cost,
and how often such a define actually succeeds.

**Measured (2026-12-22, `PreloadCorpusBenchmark`, JDK 17 arm64, 3 forks × 8 passes, machine shared).**
- Full corpus, ms per pass, off / on / incomplete-only: 739 / 804 / 892. Cold first pass (10 forks):
  751 / 947 / 1201.
- Slow resources (on vs incomplete-only, at 0 / 50 / 200 µs per lookup): on stays flat at 807 / 815 /
  810; incomplete-only scales, 897 / 1013 / 1345.
- `omitJars=reactive-streams`: 700 defines hit a failed preload and **none of them succeed**. Their
  incomplete-path walk costs only ~5 ms per pass. The cost is the preloading itself: off 802, on 1873,
  incomplete-only 999 ms. Allocation is 0.20 / 1.34 / 0.49 GB per pass.
  - Without the per-thread failed-preload memo (commit e60d181), on was 2646 ms and 2.10 GB.
  - With the memo kept rather than cleared after a successful preload, on was 1482 ms and 0.91 GB.
  - So skipping the walk would save little here. Most of the remaining gap is repeated failed
    `loadClass` calls (exceptions thrown through the delegation chain, with deep stacks under nested
    defines) for the few missing parents shared by many classes.
- `enableFieldInjection` (fresh JVM, 10 forks): one-argument 17.1 ms, 19 keys 28.2 ms; class injection
  alone 1.7 ms, class injection plus preloading enabled 16.6 ms in total.

If class-match later needs facts from parents' *bytes* (e.g. "a superclass declares method X"), a
publish-on-exit hook becomes necessary; field-inject could then use it too at no extra patching cost.

### 5. Field and accessor generation (increment 4)

`FieldInjectTransformer` handles JVM callbacks and decision routing. `FieldInjectPatch` verifies
the expected hierarchy and rewrites class bytes to add fields, accessors, the marker and any preserved
`serialVersionUID`. The copied `SerialVersionUIDAdder` is a package-private implementation helper.

- Accessors switch only on the class's **declared** store ids. The default delegates to `super` when the
  class has inherited coverage (`delegateToSuper`), otherwise — at the root of each accessor chain — to
  `weakGet`/`weakPut`. Explicit cases for inherited ids would all call `super`, exactly like the default,
  so none are generated; the patcher gets a boolean, not the inherited-coverage bitset. Every incomplete
  or under-injected case relies on this chain.
- `FieldInjectPatch` takes the `InjectDecision` itself (declared, `delegateToSuper`, detached,
  serializable) plus the verification inputs (expected superclass and interfaces); the store snapshot,
  dispatch class and matching key class are given to it once at construction. No global registry
  accessor. The marker it adds is the `KeyWithValue` copy (boot or local) that matches the selected
  dispatch — each dispatch tests `instanceof` against its own copy, so the other copy would silently
  bypass the fields. The decider is constructed with the same key class, so marker detection (replay,
  redefine routing, reserved names) compares against that copy's two names only.
- **Idea — measure before adopting: guarded `super` default for detached classes.** A detached class
  (incomplete path) always defaults to `weakGet`/`weakPut`, because the transformer can't tell whether its
  real superclass has accessors, and an unguarded `invokespecial` would fail with `NoSuchMethodError` if
  it doesn't. So a store the detached class didn't declare (e.g. hidden by an unreadable parent) goes to
  the weak store even when the superclass has a field for it. dd-trace-java's `FieldBackedContextInjector`
  avoids this with a runtime guard before delegating: `KeyWithValue.class.isAssignableFrom(Super.class)`
  (two class constants) → `invokespecial super`, else the weak store. Applied only to detached classes'
  default path, this would remove that fallback without any transform-time knowledge. It doesn't remove
  the detached class's own (possibly duplicate) fields. Measure first: how many corpus classes take the
  detached path and how many of their accesses would delegate instead of going weak (opt-in benchmark,
  incomplete-path-only run), and the cost of the guarded default (whether C2 folds the constant
  `isAssignableFrom`, and the interpreter/C1 cost) against a weak-store lookup. Not borrowed from
  dd-trace-java: its compare-free single-store shortcut — our accessors can receive ids they don't own
  (unindexed runtime stores via dispatch, untransformed subclasses inheriting an accessor), so the id
  check must stay.
- **Measure: `lookupswitch` vs an if/else chain for the accessor's id dispatch.** dd-trace-java compares
  ids in an if/else chain; we planned a `lookupswitch`. In the spike corpus almost every injected class
  declares a single store (573 injections over 545 classes), so the case that matters is one switch case
  vs one `if_icmpne`, plus the default (miss) path; 2–4 cases cover the rest. Compare both shapes for
  1, 2 and 4 declared stores, hit and miss, in the interpreter, C1 and C2, and with monomorphic and
  megamorphic accessor call sites. Expect no difference after C2 for small counts (it lowers small
  switches to compare chains); the interpreter and C1 may differ. Choose the simpler shape unless one
  is measurably faster.
  **Result (2026-12-22, `AccessorShapeBenchmark`, JDK 17, arm64, 1 fork × 3 × 1 s; machine shared, so
  only consistent gaps count): keep `lookupswitch`.** It is never measurably slower and often faster.
  - C2: tied at 1 store (~0.77 ns get hit); at 2–4 stores the if/else chain is 10–35% slower on
    monomorphic hit, miss and put (e.g. 4 stores put hit 1.01 vs 1.49 ns). Megamorphic sites (~3.3 ns)
    are dominated by the call and too noisy to separate. Geomean switch/if-else 0.91.
  - C1: no difference (geomean 1.00; individual cells ±10% inside the error).
  - Interpreter: `lookupswitch` 5–15% faster across the board, growing with store count (geomean 0.93).
  - `volatile` vs plain on the C2 hit path (arm64, for the record): get ~1.25 vs ~0.77 ns, put ~1.05 vs
    ~1.01 ns. Plain fields stay rejected.
- Injected classes implement `KeyWithValue`, or `KeyWithValue$Detached` on the incomplete path, directly
  (needed by dispatch and by marker replay; the redefine path uses which marker to pick its formula).
- **Member flags.** Fields are `private volatile transient synthetic Object`; accessors are
  `public synthetic` (OTel's `RealFieldInjector` uses the same flags; dd-trace-java uses plain
  `private transient` fields and no `synthetic`).
  - `volatile`: the dispatch reads fields without a lock — `get` always, and the double-checked
    `getOrPut`/`getOrCompute`/`remove` before taking `synchronized (key)`. A lock only orders threads
    that both take it, so with plain fields a fast-path hit could see a value stored under the lock by
    another thread (e.g. freshly built by `getOrCompute`) without its construction being visible — the
    classic broken double-checked locking, real on weakly ordered hardware such as AArch64. Keys that
    weren't injected use `GlobalObjectStore` (`ConcurrentHashMap`), which publishes safely; `volatile`
    gives injected keys the same guarantee, so the contract doesn't depend on whether a class happened
    to be injected. Cost: reads are plain loads on x86 (`ldar` on AArch64); writes add a fence but are
    rarer and still cheaper than the weak store's map operations. Release/acquire-only access would need
    VarHandles (not on Java 8). Atomicity of `getOrPut`/`getOrCompute` still comes from the key's
    monitor; `volatile` changes visibility only.
  - `transient`: injected state must never be serialised.
  - `synthetic`: marks the members as tool-generated, so tools that skip synthetic members leave them
    alone — e.g. Byte Buddy's default method ignore (so subclass proxies don't override our accessors),
    the field scans of Gson (`Excluder.excludeField`), Jackson (`AnnotatedFieldCollector`) and Kryo
    (`CachedFields`, `ignoreSyntheticFields` by default) — checked 2026-12-22 against Gson 2.15.0,
    jackson-databind 2.23.1, Kryo 5.6.2 and Byte Buddy 1.18.17 — plus coverage tools and debugger views. It has no effect on
    linking or dispatch, and none on `serialVersionUID`: the preserved UID is computed from the input
    bytes before our members are added. For class-file versions below 49 ASM writes the `Synthetic`
    attribute instead of the flag.
- **Reserved names; a conflicting class is skipped, never merged.** Field injection reserves, per class:
  fields named `__datadogStore$<n>` (following dd-trace-java's `__datadogContext$<id>`: a `__datadog`
  prefix plus `$`, which javac never generates and hand-written code doesn't use), methods named
  `$get$__dd_instrument$` / `$put$__dd_instrument$` (any descriptor — the names are already fixed by
  `ObjectStoreGlueGenerator`), and the markers `KeyWithValue` / `KeyWithValue$Detached` (the selected
  copy) in the class's own interface list. `<n>` is the store ordinal — stable within a JVM run, which is
  all the redefine path needs. Before adding anything, `FieldInjectPatch` checks the input: if the
  `ClassReader`'s `getInterfaces()` already lists a marker, return `null` (no rewrite); while rewriting,
  any declared field with the reserved prefix or declared method with a reserved accessor name sets a
  conflict flag, and at `visitEnd` a flagged rewrite is discarded and `null` returned — the class is
  defined unchanged (no marker, so replay gives it no declared stores and its stores use the weak store
  or an injected superclass). No extra parse: members are seen in the rewrite's own pass, before our
  members are added at `visitEnd`. So injection never produces duplicate members. Only the class's
  **own** members count: an inherited field of the same name is hidden, not duplicated (we always access
  our fields with the class itself as owner), and inherited accessors are what ours override.
  Out of contract: application code declaring reserved names itself (a conflicting accessor on a subclass
  of an injected class would override ours — nothing we generate can prevent that), bytes carrying our
  members from another JVM run (ordinals and packed ids are per run), and running dd-trace-java's
  field injector in the same JVM (same accessor names).
- `Serializable` injected classes (and, on the incomplete path, classes whose serializability is unknown)
  get their default `serialVersionUID` preserved before fields are added
  (prior art: dd-trace-java `FieldBackedContextInjector` + `SerialVersionUIDAdder`). Only injected classes
  pay for this; the `ClassReader` already exists for them. Existing UIDs are untouched; enums and records
  are skipped (a record without an explicit UID reports 0L). If computing the UID fails, the class is
  **not injected** and uses the weak store — instrumentation must never change serialization
  compatibility (unlike dd-trace-java, which injects anyway). On redefine the UID is recomputed from
  the input bytes; it depends only on names, flags, interfaces and member signatures, which a redefine
  can't change, so it matches. If computing it throws there anyway (environmental, e.g. OOM), that
  redefine is rejected as a schema change and the class stays as it was.
- Retransformation needs nothing (cached post-injection bytes); redefinition reproduces the original
  layout exactly, leaves uninjected classes alone, and returns input that already contains our members
  unchanged (no duplicates) — the reserved-name check above, applied on every path.

### 6. Where each part lives

| part | module | why |
|---|---|---|
| `ClassFile.header` (exists) | class-match | parsing stays with the other class-file readers |
| `ClassPreloader` (lifecycle + observer entry point), its static nested `DefineClassPatch`, boot bridge glue, `ClassDefinitionListener`, `ClassDefinitionContext` and recursion guard | **class-inject** (package `datadog.instrument.classinject`; gains an internal dependency on class-match for `ClassFile.header` — its public API takes plain names, flags and `Class` objects, so no class-match type leaks) | needs instrumentation and boot injection, which class-match shouldn't carry; not enough to warrant its own module. class-match APIs take plain inputs (names, `Class` objects, bytes), so they never need `ClassDefinitionContext` itself |
| `InjectableStores` (immutable configuration), `FieldInjectDecider` (applicability, single `ClassValue<InjectionState>`, eligibility, decisions + replay), `InjectionState` and `InjectDecision` (immutable data), `FieldInjectTransformer`, `FieldInjectPatch`, `SerialVersionUIDAdder` | field-inject (already depends on class-inject; adds class-match for `ClassHeader`, utils) | field-inject specific; state and decision types stay package-private, and a plain hierarchy summary is not a good fit for class-match (§7) |

`utils` types used: `ClassNameTrie` (key-type → ordinal, generatable at build time; a likely implementation behind the
caller's ignore predicate; types of
interest), `ClassInfoCache` (resolved-summary fallback for the incomplete path, one cache scoped by loader key id), `ClassLoaderIndex`
(definition-context loader identity without pinning the loader), `JVM` (version guards).

### 7. Wider matching

The definition listener is where class-match can later hook in: in the hook it sees the class's name and
access flags and the real parent `Class`es (the bytes could be passed too if a matcher needs them), and its payload can carry whatever compact result it needs for the
current attempt (never a `Class` or loader reference). Matchers
can keep their own compact `ClassValue` summaries over hierarchy *names*. Caveat: member reflection on
loaded parents (`getDeclaredMethods` etc.) can trigger class loading — from a transformer that means
skipped transforms — so matching on parents' members still needs define-time outlines.

No shared type summary: field-inject's applicability stays internal to `InjectionState`. Class-level
matching will need more than hierarchy membership — declared methods, annotations (`@Inherited`
semantics), default methods — captured at define time, and its type set is far larger (hundreds of
names rather than ~20, so possibly a sparse representation). A plain hierarchy bitset designed now would
likely be redone, and sharing would only save one `ClassValue` entry (~72 B) per parent class. If
class-match later builds a richer summary, field-inject can consume its hierarchy part: key types first
(bits `0..k-1`, `Serializable` at `k` unless it is itself a key type), checked once at setup, with the
"nothing to inject" fast path testing only bits `0..k`. Keeping `InjectionState` package-private makes
that a local change.

## Increments

1. **Bridge and lifecycle**: boot bridge independent of dispatch; install/uninstall tracking; works with
   bootstrap-dispatch failure and with no class injection.
2. **Parent preloading** for byte[] and direct buffers: ordering, no class initialisation, recursion
   guard, concurrency (parallel-capable and non-parallel-capable loaders), cleanup of contexts on
   exceptions.
3. **Injection state and decisions** (tests use a marker-only stub injector):
   pre-existing parents, failed definitions, unindexed stores staying weak-only, incomplete paths,
   eligibility/ignore predicate, end-to-end decisions against a resource-parsing oracle.
4. **Field and accessor generation**: hint/verify against the `ClassReader`, accessor chain with root
   fallback to the weak store, `serialVersionUID` preservation, retransform keeps layout without calling us, redefinition layout reproduction.

## Testing

- Ordering: shuffled-order loading through isolated loaders, asserting each class is transformed after
  its superclass and interfaces (see "Measurement corpus and harness").
- Transform completeness: every defined class reaches the transformer (the JPLIS re-entrancy trap).
- Decisions against a resource-parsing oracle over the sample corpus.
- Edge cases: offsets into byte arrays, direct and heap `ByteBuffer`s, missing optional parents (classes
  that fail to define), circular hierarchies (no `StackOverflowError`), upstream transformer that changes
  the superclass (not injected, no `NoSuchMethodError`), pre-agent superclasses, `Lookup.defineClass`,
  a define nested inside another transformer's callback.
- JDK 8 coverage for all of the above except the corpus tests, which need 17+ (the corpus is Spring 7).

## Left to the builder

- Exact bridge/observer API shape and glue generation (follow `ObjectStoreGlueGenerator` patterns).
- Whether to add a `ClassFile` overload that reports where the header ends, or a buffer API.
