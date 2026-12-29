# kwasm compiler

`:compiler` is a host tool for validated modules. The generated Kotlin needs
only `:core` in a mixed host. The [Gradle plugin](../wasm-gradle-plugin/README.md#kotlin-aot)
adds the sources and registry to a host build. The APIs use
`ExperimentalKwasmApi` and `InternalKwasmApi`.

```kotlin
val module = Module.decode(bytes)
val compiler = KwasmCompiler(module, KotlinGenerator(canonicalizeNaNs = true))
val function = compiler.compileFunction(3)
val loop = compiler.compileRegion(3, listOf(7, 2))
val result = compiler.compileModule()
val files = result.kotlinSources()
```

Indices include imported functions. The example loop is instruction 2
inside instruction 7 of function 3. Complement a parent index for its else
arm. Whole-module generation visits local functions. To compile selected
loops in a function whose other instructions require the VM, use
`compileModule(sites = listOf(CompilationSite(3, listOf(7, 2))))`.
Each distinct site has one entry in `result.regions` and consumes the
shared method budget at most once. A declined body keeps its VM
implementation. Integer calls transfer to the common dispatcher, so
recursive calls, imports and mutable tables use the same stack limits and
binding resolution as the interpreter. The [study](../benchmarks/module-study/README.md)
builds complete hosts and compares levels on identical guests.

## Generator contract

[RegionPlan](src/commonMain/kotlin/io/heapy/kwasm/compiler/KwasmCompiler.kt)
provides the typed CFG, live block parameters, selected loop passes,
entry points and unpaid source exits. A backend can return source, a
`CompiledRegion` or a refusal. It must preserve the
[execution boundary](../wasm-core/EXECUTION.md#state-at-an-execution-boundary).

A method reads locals and operands from `CompiledFrame.slots` and uses
primitive variables until a call, guard failure, interrupt or return.
Memory access uses the current contiguous buffer and logical length.
A short checkpoint slice, paged memory, custom costs or a listener stays in
the VM. After a successful backedge poll the interval starts again. A failed
poll spills the complete pre-branch tuple and leaves the branch unpaid.
Only the dispatcher can park. Snapshots therefore carry ordinary Wasm
frames and can resume without the generator or artifact.

Single-block loops can use a non-wrapping trip count, hoist pure invariant
expressions and prove a complete address range. An inconclusive proof
keeps the original predicate or per-access checks. A successful larger
access covers a later shorter access only at the same SSA base.
`LoopPasses.None` and individual flags support comparisons on the same CFG.

## Managed references

For the experimental reference path, pass
`KotlinGenerator(references = ManagedCalls.Inline)` or
`ManagedRegisterGenerator(ManagedCalls.Inline)`. Both use the same validated
SSA, block parameters, per-site recovery maps and [frame protocol](../wasm-core/EXECUTION.md#compiled-functions-and-loops).
The register generator emits an in-memory program, so only that host needs
`:compiler` at run time. A generated Kotlin registry needs only `:core`.
The regular integer generators still decline reference operations.

* `Dispatch` compiles reference tests, casts and GC reads. The dispatcher
  executes calls.
* `Guard` additionally checks a `call_ref` target against the first compatible
  local function at that site, then dispatches the call.
* `Inline` uses that guard for a single field or a bounded indexed read.
  Unrecognized callees, changed targets and imports still dispatch.

Reference indices in `SsaValue.type` belong to `ScalarFlow.module`.
`SsaInstruction.effect` distinguishes reads of mutable storage from pure
expressions, calls and possible traps. Writes to GC objects stay in the VM.
Pass a trailing callback to `KwasmCompiler` to collect `CompilationIssue`
with the stage and failing source position. See the [experiment](../benchmarks/optimizing/README.md#managed-loops)
for differential and coverage checks.

## Direct guest calls

`KotlinGenerator(procedures = ProcedureMode.Shared)` can link one distinct
direct local callee without recursion. `Inline` asks the Kotlin compiler to
inline the same helper. `InlineOrShared` falls back to the helper if the
callee exceeds `inlineBudget`. All three limit the child to 256 source
instructions, 48 blocks, 96 exits and 128 scratch slots. The child cannot
link another helper. Ineligible calls and the default `Dispatch` leave the
operation to the VM. The source budget charges a shared helper once per
admitted caller. The registry emits one copy per callee.

The [Gradle plugin](../wasm-gradle-plugin/README.md#linked-regions) exposes
shared calls and managed reference operations through `Optimization.LINKED`.
Pass the function and loop boundaries selected for the intended export in
a region profile. The generated registry runs with the ordinary runtime.

A loop can start below a `try_table` when the VM keeps the enclosing handler.
`visitLoops` leaves legacy catch paths unaddressable. See the [recovery
protocol](../wasm-core/EXECUTION.md#compiled-functions-and-loops) and
[call comparisons](../benchmarks/optimizing/README.md#calls-exits-and-reentry).

## Module selection

Pass `modulePasses = ModulePasses()` to `KotlinGenerator` to enable the
[interprocedural passes](src/commonMain/kotlin/io/heapy/kwasm/compiler/ProcedurePlan.kt).
Roots include startup, exports, element segments and escaped function
references. The compiler can fold integer expressions and immutable local
globals and reuse earlier bounds checks within a block. It can inline
single-block leaves costing at most 24 source instructions, with a total
expansion budget of 48 per caller. Guards precede the call checkpoint.

* For a predicted table call, check the current slot, function index and
  defining instance. A miss returns to the original `call_indirect`.
* Only `HostImport.constantI32(value)` guarantees an immutable host result.
  The generated guard checks the current binding and the heap policy.
  An ordinary import with the same type still reaches the host dispatcher.
* `promoteGlobals = true` keeps integer globals in primitive variables across
  loop iterations. The method flushes changes on exits and refuses potentially
  aliased bindings.

`compileModule(profile, codeBudgetBytes)` accepts a
`CompilationProfile.parse(store.exportCompilationProfile(module))` from a
profiled run. A matching SHA-256 orders functions and inline candidates by
observed entries plus backedges. Isolated loops use only their enclosing
function's backedge count. This cannot distinguish sibling loops.
Zero-count sites stay in the VM.
A mismatched profile sets `ignoredProfile` and uses ordinary selection.

For exact loop weights, enable `Store.enableRegionProfiling(module)` on a
stepped run. Pass its `regionProfile()` to `CompilationProfile.fromRegions`.
An optional second observation from the compiled run records entry lengths,
unpaid exit PCs, target counts and guard failures. Each run has its own
charge. `CompilationProfile.parse(text, module)` rejects a different digest,
unknown schema, overflow, ambiguous regions and inconsistent histograms.
`kwasm-regions-1` stores module-relative indices and counts. Profiles and
cache state stay out of guest snapshots.

Use `profile.selectRegions` to compare frequency, closed-loop and savings
policies against that trial. Provide per-generator and per-host prices and
an expected number of stores and calls. The savings policy greedily ranks
positive expected savings per byte, excludes overlapping roots, pays each
binding per store, and can leave the entire workload in the VM. Supply the
selected sites to `compileModule`. Budgets count generator output before
registration metadata. [Calibration and controls](../benchmarks/optimizing/README.md#selection-and-host-costs).

## Platform code

On JVM 17, `JvmGenerator` emits class files for the baseline SSA.
`compileModule().jvmArtifact()` returns a Kotlin registry and the class
files it references. Include them at compile time and in the host jar.
For on-demand compilation the same generator can define hidden classes.

```kotlin
val cache = SharedCodeCache(maxBytes = 1 shl 20)
val armed = store.installJvmLoop(module, function = 0, path = listOf(0), backedges = 8, cache = cache)
```

This arms a loop at instruction zero. Choose the threshold from a workload
measurement. The callback runs synchronously on the first eligible transfer.
A cache miss can compile. A rejected request leaves execution in the VM.
`module.visitLoops` enumerates candidate paths, including loops inside
`try_table`. A null path means the loop lies inside a legacy catch arm.
Pass the target generator to skip functions whose parameters or locals
cannot enter its SSA frame. This avoids reserving unsupported loops in the
VM. The function result signature does not constrain an isolated loop.

```kotlin
val generator = JvmGenerator(store.config.canonicalizeNaNs)
module.visitLoops(generator) { function, path ->
    if (path != null) store.installJvmLoop(module, function, path, backedges = 8, cache = cache)
}
```

The check is necessary but does not predict successful compilation.
Use `closedLoopsOnly = true` to skip
regions that would leave to dispatch a call. This filter is part of the cache key.

`NativeGenerator` targets a single counted i32 loop with an empty label
signature and a proven memory extent. C and LLVM IR share a
[counted entry](../wasm-core/src/wasm/core/CompiledLoop.kt). Emit a static
registry with `nativeSources` and link the symbols in registry order.
The [host adapter](../benchmarks/module-study/src/foreign/kotlin/io/heapy/kwasm/study/Kernels.kt)
pins the frame, interrupt flag and current contiguous memory for one call.
The desktop tests also bind dynamically compiled C or an exact machine
template through `installJitLoop`. iOS builds omit both loaders.

## Static host

`module.compileStatic()` generates a self-contained `KwasmAot` class.
It accepts a closed module of bounded, trap-free integer leaves with at
most 64 KiB in one unshared wasm32 memory. Memory addresses must be
constant and fit within the initial byte length, including one-byte pages.
Imports, start functions, tables, tags, non-function exports and
suspension require a mixed host. Inspect `uncovered` for the rejected paths
and size limits. No guest start function runs during generation.

Each instance owns an initialized idle image. Call a typed `functionN` by
absolute index or `invoke(name, vararg args: Long)` with integer bits.
`snapshot()` returns a copy. To continue in a regular host call
`KwasmSnapshot.restore(image, Module.decode(originalBytes), Store(StoreConfig(canonicalizeNaNs = true)))`
and invoke the next export. Restoration requires the original guest.
The static host has no dynamic loader or continuation reader.

## Code lifetime

A [shared cache](src/commonMain/kotlin/io/heapy/kwasm/compiler/SharedCodeCache.kt)
keys a region by binary SHA-256, ABI, backend, architecture, CPU features,
numeric profile, options, function and root body. Compiler callbacks receive
a byte budget and cooperative deadline. Byte and entry limits bound resident
code. An in-flight duplicate falls through to the VM. A failed clock read
or compiler callback releases its reservation so a later attempt can run.
Eviction immediately
retires the handle and the last executing caller releases the resource.
Retired in-flight resources can temporarily exceed the resident budget.
A store drops a retired binding on its next attempted entry or when you
arm that loop again. Temporary guard failures leave the binding intact.
Never capture an instance, an imported address or a guest buffer in cached code.

## Checks

```sh
./gradlew -Pkwasm.validatedStackChecks=true :compiler:jvmTest :compiler:macosArm64Test :gradle-plugin:test
```

The JVM fixture generator compiles the same [guest](src/jvmFixtureGenerator/contract.wat)
for both test targets. Tests compare loop schedules, guarded calls, generated
JVM classes and static state against source execution. The
[platform tests](../benchmarks/module-study/README.md#correctness) also link
the actual foreign code and check traps, growth, fuel and recovery.
