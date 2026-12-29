# kwasm

[![CI](https://github.com/heapy/kwasm/actions/workflows/ci.yml/badge.svg)](https://github.com/heapy/kwasm/actions/workflows/ci.yml)
[![CodeQL](https://github.com/heapy/kwasm/actions/workflows/codeql.yml/badge.svg)](https://github.com/heapy/kwasm/actions/workflows/codeql.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

kwasm is a suspendable WebAssembly runtime written in common Kotlin for Kotlin
Multiplatform. Guest execution is an ordinary Kotlin coroutine: host imports
may suspend, cancellation is observed at deterministic checkpoints, fuel can
trap or park execution, and the guest stack is explicit heap state that can be
snapshotted.

> **Experimental · 0.1.0-SNAPSHOT**
> See [compatibility](#compatibility) for supported Wasm features and tested platforms.
> An independent security review remains open. Do not rely on kwasm as a security boundary.

The implementation contract and requirement IDs live in
[kwasm-spec.md](kwasm-spec.md).

This project uses the Maven group `io.heapy.kwasm`. The
[jasonwyatt interpreter](https://github.com/jasonwyatt/KWasm) and
[KWasm Kubernetes operator](https://kwasm.sh) are separate projects.

## Why kwasm?

- **Suspension is native.** `Instance.invoke` and every host-import call site
  are `suspend`; an import can wait without occupying a thread.
- **Coroutine lifecycle is part of the VM.** Cancellation poisons the store,
  explicit pause requests produce coordinated safe points, and fuel can be
  used as a scheduling primitive.
- **State is portable data.** Memories, tables, globals, value/call stacks,
  segment state, pending imports and bindgen calls in both directions have a
  versioned snapshot format bound to the SHA-256 of the exact module bytes.
- **The runtime is common Kotlin.** Core semantics do not delegate to a
  browser engine or use JVM reflection.
- **Capabilities are explicit.** A guest receives only the host imports and
  WASI preopens supplied by the embedder.

## Compatibility

kwasm runs **WebAssembly Core 3.0 modules** and **WebAssembly components**.
The [Kotlin 2.5.0 command](#run-a-kotlin-script-as-a-wasi-command) built with
`wasmWasi` uses Preview 1 directly. The same binary packaged with a command
adapter runs as WASI 0.2.12. The Kotlin HTTP sample uses a 0.2.9 component.

| Guest or feature | Support |
| --- | --- |
| [Core 3.0](kwasm-spec.md#32-feature-matrix) | Core 1.0 and 2.0 features plus WasmGC, typed function references, tail calls, standard exception handling, extended constant expressions, multiple memories, Memory64 and Table64. [Store limits](#store-limits-and-lifecycle) apply. |
| Optional Core proposals | Select [extensions](kwasm-spec.md#32-feature-matrix) in `ModuleFeatures`. Pass the same options to `Module.decode` and `ModuleValidator.validate`. [Pinned checks](wasm-tck/README.md#proposal-corpora) and [draft numeric operations](benchmarks/proposals/README.md#binary16). |
| SIMD | All 236 fixed-width `v128` instructions and all 20 Relaxed SIMD instructions. Relaxed SIMD uses one deterministic profile. |
| [Kotlin `wasmWasi`](wasm-bindgen-runtime/KOTLIN_WASM_COMPATIBILITY.md) | CI runs guests built with **Kotlin 2.5.0 and 2.4.21** on the JVM and Kotlin/Native (Linux x64). Both compilers are tested with standard `try_table` and legacy `try`/`catch` exception handling. |
| [Kotlin `wasmJs`](wasm-bindgen-runtime/RUNTIME_ABI.md#required-guest-memory-and-function-exports) | The host must supply JavaScript-specific imports. CI checks the generated allocator and callbacks in Node.js 24. |
| [WASI Preview 1](#wasi-preview-1) | `:wasi` supplies `wasi_snapshot_preview1` imports using guest memory 0. Files and [sockets](wasm-wasi/README.md#sockets-and-signals) require explicit preopens. |
| [Component Model](wasm-wasi-components/README.md#runtime-boundaries) | `:component` decodes and links nested modules, implements the Canonical ABI, resources, maps, name attributes, async tasks, futures, streams and cooperative threads. |
| [WASI 0.2](wasm-wasi-components/README.md#version-and-world-coverage) | The seven stable packages of 0.2.12 include streaming I/O, filesystem, HTTP and sockets. Network access requires an explicit grant. |
| [WASI 0.3](wasm-wasi-components/README.md#version-and-world-coverage) | The six stable 0.3.3 packages cover CLI, clocks, random, filesystem, sockets and HTTP. All eight worlds link in both ABI forms. Execution evidence covers the [listed guests](wasm-tck/components/p3.json). |
| [Core Threads](#cooperative-core-threads) | `ModuleFeatures(threads = true)` enables shared memories, atomics and cooperative scheduling in a Store. |
| Wide Arithmetic | Opt in at decode time with `Module.decode(bytes, features = ModuleFeatures(wideArithmetic = true))`. |

The [Kotlin bindings](#bindgen-and-gradle-plugin) use a separate Core ABI
with one wasm32 memory. [WASI component hosting](wasm-wasi-components/README.md)
resolves each interface independently, so 0.2 and 0.3 imports can coexist.
Select the exact export when a guest has multiple enabled commands.

### Supported targets

| Host | Gradle target | Verification |
| --- | --- | --- |
| JVM (JDK 17+) | `jvm` | Core and WASI suites on JDK 17, Linux x64 |
| Linux | `linuxX64`, `linuxArm64` | Core and WASI suites on both architectures |
| macOS | `macosArm64` | Core and WASI suites |
| iOS | `iosSimulatorArm64`, `iosArm64` | Core and WASI suites on the simulator. CI compiles the device target without running it. |
| Android (API 26+) | `android` | Compilation and host tests on JDK 17. No emulator or device tests. |

`:core`, `:component`, `:wasi`, `:wasi-components` and `:bindgen-runtime`
share these host targets. `:bindgen-api` and
`:annotations` also declare experimental `wasmJs` and `wasmWasi` guest targets.

### Conformance

[Current WASI evidence](wasm-tck/components/README.md#which-members-ran)
covers seven 0.2 and 50 0.3 entry points. The [earlier five-host verification](wasm-tck/components/RESULTS.md#results) ran
**65,199 Core commands** in each of three modes (default VM, single-stepping
and canonical arithmetic NaNs). All 977,985 executions passed without
exclusions. Each host also passed **123 WASI cases** covering 72 Preview 1
fixtures, 3 WASI 0.2 entries and 48 WASI 0.3 entries.
The report lists the [selected entries](wasm-tck/components/RESULTS.md#component-coverage)
and [JVM and Native measurements](wasm-tck/components/RESULTS.md#host-costs).

All eight [snapshot fixtures](wasm-tck/components/RESULTS.md#transfer) matched
byte for byte across the five hosts, including a component timer and a partial
write. For [portable recovery](#snapshots), use the same kwasm revision and
guest bytes, compatible limits and `StoreConfig(canonicalizeNaNs = true)`.
Deterministic replay also requires deterministic host imports.

See the [TCK instructions](wasm-tck/README.md) to reproduce the runs,
including JVM WAT replay and comparisons with Wasmtime. Without corpus
paths, Gradle runs the repository fixtures only.

## Choosing a host boundary

| Workload | What the host owns | Where to start |
| --- | --- | --- |
| Compiler plugins | Keep compiler objects in the host. Pass a batch of inputs to a guest and apply its diagnostics or edits in the host. Cache the decoded module across compilations. | [Module reuse](benchmarks/README.md#reusing-a-decoded-module) and [typed imports](#suspendable-host-imports) |
| Dynamic native UI | Keep widgets, lifecycle and the UI dispatcher in the app. A guest can submit a list of changes and receive events through a suspendable interface. Release callbacks when the view closes. | [Kotlin bindings](#bindgen-and-gradle-plugin) and [reference lifetimes](#wasmgc-memory-and-reference-lifetime) |
| Stateful functions | Give each invocation its own store. Persist the module identity and snapshot together. Make replay of each parked import safe before committing external effects. | [Snapshots](#snapshots) and the [cross-host test](samples/wasi-cli/src/hostTest/kotlin/CommandTransfer.kt) |
| Command-line scripts | Compile the script separately and pass its Wasm file and arguments to the Native host. | [Runnable Kotlin/WASI example](#run-a-kotlin-script-as-a-wasi-command) |

The [compiler plugin](benchmarks/compiler-plugin/README.md) runs a Kotlin/Wasm
graph analysis inside the JVM process of the Kotlin/Native compiler. The
[UI workload](benchmarks/optimizing/REGIONS.md) exercises layout, scrolling
and host callbacks. Running the compiler itself as a guest and rendering
native widgets remain untested.

## Modules

| Gradle project | Purpose |
|---|---|
| `:annotations` | Shared pre-1.0 and internal API opt-in markers |
| `:core` | Bounded binary decoder, validator, common IR, runtime state and suspendable interpreter |
| `:component` | Component Model decoder, linker, canonical transfers, scheduler and graph snapshots |
| `:snapshot` | Versioned snapshot encode/inspect/restore and host-state hooks |
| [`:compiler`](wasm-compiler/README.md) | Optional SSA compiler for module AOT and hot loops |
| `:wasi` | Coroutine-friendly WASI Preview 1 host module plus in-memory and confined host filesystems |
| `:wasi-components` | [Versioned WASI interfaces](wasm-wasi-components/README.md) for commands, services and middleware |
| `:bindgen-api` | Shared boundary annotations and versioned scalar ABI |
| `:bindgen-ksp` | KSP processor for host/guest boundary source generation |
| `:bindgen-runtime` | kwasm `Instance` and linear-memory adapter for generated host clients |
| `:gradle-plugin` | Guest build discovery, bindings, resources and [Kotlin AOT](wasm-gradle-plugin/README.md#kotlin-aot) |
| `:tck` | `wast2json` model/runner, tracked exclusions, and fuzz/differential seams (wasmtime + wasm3 oracles) |
| `:benchmarks` | JVM/Native performance evidence, normalized history, and regression gates |
| `:test-support-wat` | WAT composer for tests, samples and benchmarks |
| `:samples-cli` | End-to-end JVM smoke program |
| `:samples-wasi-cli` | JVM and Kotlin/Native hosts for Core and component commands, with a Kotlin/Wasm guest |

The reserved publication coordinates are under `io.heapy.kwasm`, including
`kwasm-core`, `kwasm-component`, `kwasm-snapshot`, `kwasm-compiler`, `kwasm-wasi`,
`kwasm-wasi-components`, `kwasm-bindgen-api`,
`kwasm-bindgen-runtime`, and `kwasm-bindgen-ksp`. Until a release is published,
consume the projects from a source checkout or publish the snapshot artifacts
to your local Maven repository.

## API stability

During development we change APIs and snapshot formats whenever this
improves correctness, simplicity, performance or quality. Pin the runtime
revision on both ends of a snapshot transfer. There is no migration
support for snapshots created by earlier formats.

Public runtime, snapshot, WASI and bindgen APIs carry the warning-level
`@ExperimentalKwasmApi` marker. Opt in at the narrowest practical declaration
or file.

```kotlin
import io.heapy.kwasm.ExperimentalKwasmApi

@OptIn(ExperimentalKwasmApi::class)
suspend fun runGuest(wasmBytes: ByteArray) {
    // Use kwasm APIs here.
}
```

The marker lives in the lightweight `kwasm-annotations` artifact and is
exported transitively by the public kwasm modules.

The error-level `@InternalKwasmApi` marker covers declarations shared by
kwasm modules, including the decoder, instruction types, snapshot state
and benchmark controls. Use `Module.decode`, `Instance.invoke`,
`Instance.resume`, `Store.fuel` and the `:snapshot` codec in applications.

## Build from source

Prerequisites are a JDK 17 installation and the platform SDK required by the
target being built. Use the checked-in Gradle wrapper:

```shell
./gradlew :core:jvmTest \
  :snapshot:jvmTest \
  :compiler:jvmTest \
  :wasi:jvmTest \
  :component:jvmTest \
  :wasi-components:jvmTest \
  :bindgen-api:jvmTest \
  :bindgen-runtime:jvmTest \
  :bindgen-ksp:test \
  :gradle-plugin:check \
  :test-support-wat:jvmTest \
  :benchmarks:jvmTest \
  :benchmarks:performanceGateToolTest \
  :tck:jvmTest \
  :tck:verifyTckExclusions \
  :tck:verifyWast2JsonExclusions \
  :tck:verifyWasiTestsuiteExclusions
```

Run the WAT-to-runtime smoke program:

```shell
./gradlew :samples-cli:run
```

### Run a Kotlin script as a WASI command

The [sample](samples/wasi-cli) compiles [Sum.kt](samples/wasi-cli/src/wasmWasiMain/kotlin/Sum.kt)
to a Kotlin/Wasm command. The JVM and Kotlin/Native hosts load the same
file at runtime and pass the remaining arguments through WASI Preview 1.

```sh
./gradlew :samples-wasi-cli:compileDevelopmentExecutableKotlinWasmWasi \
  :samples-wasi-cli:linkDebugExecutableMacosArm64
build=samples/wasi-cli/build
cli="$build/bin/macosArm64/debugExecutable/kwasm.kexe"
guest="$build/compileSync/wasmWasi/main/developmentExecutable/kotlin/kwasm-samples-wasi-cli.wasm"
"$cli" --stats "$guest" 10 -3 35
# sum = 42
```

On Linux, use `LinuxX64` or `LinuxArm64` in the link task and `linuxX64`
or `linuxArm64` in the executable path. To measure a release build, use
`compileProductionExecutableKotlinWasmWasi` and `linkReleaseExecutableMacosArm64`
or its Linux counterpart. The output directories then change to
`productionExecutable` for the guest and `releaseExecutable` for the host.

To run the same file on JDK 17, keep `build` and `guest` from above.

```sh
./gradlew :samples-wasi-cli:stageJvmCommand
java -cp "$build/command/classes:$build/command/lib/*" io.heapy.kwasm.cli.MainKt "$guest" 13 29
# sum = 42
```

For a Preview 1 only host, add `-Pkwasm.cliComponents=false` to the
Native link or JVM staging command. This omits the component libraries
and disables `--entry`. Both packages omit the optional compiler.

Use the default build with another Preview 1 command exporting `_start`
or with a component exporting `wasi:cli/run`. After [staging component guests](wasm-tck/components/README.md),
run the packaged Kotlin command and a pure 0.3.3 command.

```sh
suite=build/wasi-components/suite
"$cli" "$suite/sum-p2.wasm" 10 -3 35
# sum = 42
"$cli" --entry=wasi:cli/run@0.3.3 "$suite/pure-p3.wasm" x
```

The [host](samples/wasi-cli/src/hostMain/kotlin/io/heapy/kwasm/cli/Command.kt)
limits the logical GC heap and linear memory to 64 MiB each and tables to
one million live slots in total. It forwards standard output, standard
error and the process exit code. `--stats` reports heap, quota, storage and code cache
counters on standard error. Standard input is empty, with no inherited environment or preopened
directories. Use this example with trusted commands. It sets no fuel or
wall-clock limit.

To test [snapshot transfer](samples/wasi-cli/src/hostTest/kotlin/CommandTransfer.kt)
from JVM to an arm64 iOS simulator, run the following on an Apple silicon
Mac with Xcode and an installed simulator.

```sh
./gradlew :samples-wasi-cli:iosSimulatorArm64Test
```

For a desktop host, use `macosArm64Test`, `linuxX64Test` or `linuxArm64Test`
on the corresponding platform.
The JVM test parks the production-linked command just before its first
write and saves `samples/wasi-cli/build/jvm-command.kwasm`. The Native
test independently captures the same guest, compares the bytes, then
restores the JVM file into a fresh instance with rebound streams. It
checks the live heap counts and verifies the result appears exactly once.
The test uses deterministic clock and random sources. A host handling
external effects must arrange safe replay for each suspendable import.

Examples of platform-specific verification:

```shell
./gradlew :core:linuxX64Test
./gradlew :core:iosSimulatorArm64Test
./gradlew :core:compileAndroidMain :core:testAndroidHostTest
```

Kotlin/Native downloads its compiler distribution on the first native build.
Apple targets require macOS and Xcode. An iOS device target is compiled in CI
but cannot be run without a provisioned device.

The interpreter's value stack carries a type tag per slot. Module validation
already establishes the operand types and stack heights, so the tag and bounds
assertions in the typed accessors are off by default and those accessors stay
branch-free on every target. With them off, an access that a validation bug
lets through reads the wrong slot instead of failing. Turn them on to make such
a bug surface as an `IllegalStateException` at the access:

```shell
./gradlew :core:jvmTest -Pkwasm.validatedStackChecks=true
```

The flag is a compile-time constant, so it applies the same way on JVM,
Android and Native, and an off build carries no residual branch. CI runs the
core and TCK suites once with the checks enabled.

## Quick start: decode and invoke

Within this repository, add `implementation(project(":core"))` to a
`commonMain` source set. For a separate local build, first run
`./gradlew :core:publishToMavenLocal` and depend on
`io.heapy.kwasm:kwasm-core:0.1.0-SNAPSHOT`.

```kotlin
import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.Instance
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import kotlinx.coroutines.withTimeout

suspend fun add(wasmBytes: ByteArray): Int {
    val module = Module.decode(
        wasmBytes,
        validationLimits = ModuleValidationLimits(
            maxModuleSizeBytes = 16L * 1024 * 1024,
            maxMemoryBytes = 16L * 1024 * 1024,
        ),
    )
    val store = Store(
        StoreConfig(
            limits = ExecutionLimits(
                maxFrames = 4_096,
                maxValueStackSlots = 262_144,
                maxLocalStackSlots = 262_144,
                maxMemoryBytes = 16L * 1024 * 1024,
                maxTableElements = 100_000,
                maxGcArrayElements = 1_000_000,
                maxGcHeapBytes = 32L * 1024 * 1024,
            ),
            checkpointInterval = 4_096,
            fuelEnabled = true,
            initialFuel = 1_000_000,
            fuelExhaustionPolicy = FuelExhaustionPolicy.Trap,
        ),
    )
    try {
        val instance = Instance.instantiate(store, module)
        val result = withTimeout(1_000) {
            instance.runStart()
            instance.invoke(
                exportName = "add",
                arguments = listOf(Value.I32(20), Value.I32(22)),
            )
        }
        return (result.single() as Value.I32).v
    } finally {
        store.cancel()
    }
}
```

`Module.decode` decodes and validates the bytes. For repeated calls, cache
the decoded module and share it across stores. Use `module.exports` to
enumerate declarations and `module.export(name)` to look one up before
instantiation. The module owns a single index of names. Each instance
resolves them against its own bindings through methods such as
`instance.exportedFunction(name)` and `instance.exportedMemory(name)`.

Execution plans belong to the store. Instances of the same decoded module
in one store reuse plans while reading their own memories and locals.
`store.codeCacheStats()` reports body counts, specialization decisions and
primitive payload sizes while idle or parked. `registerCandidates` and
`registerPrograms` count attempted and admitted register plans.
`registerCodeBytes`, `registerSiteBytes`, `registerScratchBytes` and
`registerKernelBytes` measure encoded words, packed source positions,
shared workspace and the budget reserved for kernel bindings.
`registerAccumulatorTransfers` and `registerSuperinstructions` count
static selections in admitted programs. The default [schedule C](benchmarks/REGISTER_STUDY.md)
uses superinstructions without an accumulator. Exhausting a cache budget
falls back to on-demand lowering. Snapshots omit this cache.
See [execution and code generation](wasm-core/EXECUTION.md) for the common
IR, interpreter tiers and state at exits. The [Core 3.0 measurements](benchmarks/CORE-3.0.md)
compare startup, scalar guests and SIMD audio on JVM and Native.
[Store profiling](wasm-core/EXECUTION.md#profiling-and-tier-selection) and
[precompiled vector loops](wasm-core/EXECUTION.md#optional-vector-kernels) are opt-in.
The [measurements](benchmarks/vector-study/LOOPS.md) cover throughput, startup
and guest coverage. For whole functions and hot regions see the experimental
[compiler](wasm-compiler/README.md), [Gradle integration](wasm-gradle-plugin/README.md#kotlin-aot)
and [platform results](benchmarks/module-study/MODULES.md).
The default runtime has no Vector API, ASM or Clang dependency.

The manual [Performance workflow](.github/workflows/performance.yml) measures
iOS incremental footprint and runs pinned Chasm/CoreMark comparisons on JVM and
Native. Select `compare_with_main` to enforce the self-history gate against
a fresh build of `main` on each runner.

Use a separate store for each independent request or plugin lifetime.
A store is confined to one executing coroutine. Use `addFuel` and
`requestPause` for cross-dispatcher control. Cancel the store when its
work ends, including on failure.

On a fresh instance call `runStart()` once before invoking exports. It
runs the optional Wasm start section. A WASI command also has a separate
`_start` export. When restoring a parked invocation, use `resume()`
directly so initialization and earlier effects are not repeated.

### Store limits and lifecycle

The operand stack and local stack each default to 1,048,576 slots.
The operand limit also applies to each constant expression during instantiation.
`maxLocalStackSlots` counts parameters and declared locals across all live
guest calls. A call that would exceed it traps with `CALL_STACK_EXHAUSTED`.
Tail calls release the previous frame before reserving locals for the next
one. Snapshot restore requires the same limits.

`ExecutionLimits.maxMemoryBytes` and `maxTableElements` bound the logical
storage of distinct bindings across a store. Both default to `Long.MAX_VALUE`.
`ModuleValidationLimits.maxMemoryBytes` optionally caps each declared memory,
including its maximum. The default admits the full Wasm address space.
The backend checks signed byte counts before allocation. Growth returns
`-1` on refusal.

Guest pages default to 64 KiB. With `ModuleFeatures(customPageSizes = true)`,
`(memory 3 10 (pagesize 1))` starts with three bytes. Imports must match
the page size. Guest `memory.size` and `memory.grow` count guest pages.
A memory up to 256 MiB uses one array with up to 50% spare growth capacity.
Larger memories use sparse 64 KiB storage blocks. Untouched blocks read as
zero and uniform blocks share a fill range. Partial writes allocate blocks
on demand. Set an explicit quota because writes can exhaust host memory.
`store.storageStats()` reports `memoryBytes` and `memoryCapacityBytes`,
excluding range metadata, temporary copies and snapshots.

For guest-to-host bindgen calls, `StoreConfig.maxPendingHostResults` and
`maxPendingHostBytes` bound the number and payload bytes of results awaiting
collection across all instances and registries. Both default to unlimited.
`storageStats()` reports both counters. [The bindgen ABI](wasm-bindgen-runtime/RUNTIME_ABI.md)
also defines limits for individual requests and per-instance tables.

The first successful link binds a memory or table to one store for its
lifetime. Aliases and sibling instances count it once. Restore replaces the
target's unique resources within the remaining store budget. All aliases
observe changes to shared mutable storage, including a rollback on restore.
Use separate resources for independently recoverable guests. `loadInto`
and `store` transfer ranges between guest memory and a host buffer without
temporary slices. Scalar operations such as `loadI32` and `storeI64` use
little-endian order and support unaligned addresses. A buffer borrowed
from `memory.borrowBytes()` covers exactly the live range and expires on
nonzero growth or restore. Borrowing can trim spare capacity and copy the
buffer. It throws above `MemoryInstance.MAX_CONTIGUOUS_BYTES`. Use `Long` for
`byteSize`, page deltas, offsets and bulk lengths. Each host array slice is
still bounded by `Int`.

The per-array limit defaults to 10,000,000 elements. A larger guest GC
allocation traps with `ARRAY_TOO_LARGE`. Set `maxGcHeapBytes` to cap the
reachable WasmGC graph across **all instances in the store**. It defaults
to `Long.MAX_VALUE` (unlimited). A request that still exceeds the budget
after tracing live objects traps with `GC_HEAP_EXHAUSTED`. A trap during
constant evaluation causes instantiation to fail. Restore requires matching
limits and checks the graph that would remain after replacing the target.

Within an invocation `store.fuel` includes the current instruction slice.
Across dispatchers, observe `store.controller.fuel`. Its balance is settled
before host imports, pauses, fuel waits and invocation exit. `onCheckpoint`
reports the next source PC in the active body. An instruction paused before
execution remains unpaid until it can run.

If pause requests overlap, the guest stays parked until the newest handle
resumes. A new handle can observe a guest that is already parked.
`awaitPaused()` fails if the request was released or the store lifetime
ended. Before capturing a snapshot, also call `store.awaitSnapshotCapturable()`
to wait for the execution gate.

Cancelling a store or its parent job also cancels the active interpreter
invocation, even for direct callers outside `store.scope`. Cancellable host
imports, fuel waits and pauses wake up. A blocking host operation must
cooperate with cancellation to stop promptly. Once the store lifetime ends,
use a fresh store to restore a snapshot.

Cancelling an invocation poisons the store. Discard the instance and its
store or restore a compatible snapshot before executing more guest code.

### WasmGC memory and reference lifetime

`StructObject` and `ArrayObject` own their storage directly. Read a slot
with `objectValue[index]`. Calling `toList()` materializes all immediate
values, including boxed numbers. Heap nodes compare by identity, even when
their contents match.

Call `store.gcHeapStats()` when the store is idle or parked to get
`liveBytes`, counts of reachable arrays, structs, exceptions and continuations, and the
cumulative `allocatedObjects` and `allocatedBytes` from guest execution
and initialization. Restored and imported objects count toward the live
budget. Only new guest allocations increase the cumulative counters.
`store.gcTraceStats()` reads the number of quota checks, actual boundary
and allocation-pressure traces, and visited nodes without walking the heap.
Manual inspections and snapshot validation are excluded.
To count the types and lengths being allocated, implement
`ExecutionListener.onStructAllocated` and `onArrayAllocated` and pass the
listener to `StoreConfig`.

| Guest data | Logical charge |
| --- | --- |
| Each array, struct, exception or continuation | 16 bytes, including empty objects |
| Numeric array elements | 1, 2, 4, 8 or 16 bytes each, according to storage type |
| Reference array elements | 8 bytes each |
| Struct fields | 8 bytes each, or 16 for a vector |
| Exception arguments | 16 bytes each |
| Continuation entry, bound arguments, suspended locals and operands | 16 bytes per value |
| Suspended function and control frames | 32 bytes per frame |

With `stackSwitching`, a guest `suspend` transfers control to a matching
`resume` handler. A missing handler raises `UnhandledWasmSuspension`.
Each continuation is usable once, even through multiple aliases.
The current snapshot format records consumed handles and saved frames,
including references and exception handlers. A Core image is confined to
one instance. A thread or component graph can carry a suspended continuation
through calls between its members. Each frame resumes in its original
instance, even if another member used `cont.bind` to supply arguments.
An owner outside the captured graph causes capture to fail.

For example, an array of five million `i64` elements costs 40,000,016
bytes. With a 64 MiB limit, keeping the array in a global while allocating
a second one traps. Clear the global and drop the last reference first,
and both allocations can succeed. The store then reports 80,000,032
cumulative bytes and 40,000,016 live bytes while it holds the second array.

These portable charges exclude host object headers, opaque host resources,
linear memory, tables, stack buffers and the cost of tracing. They cannot
predict process memory or host GC pauses. A finite budget checks guest
entry, host returns and resumption. Numeric calls can reuse a conservative
bound while allocations are charged and guest instructions move existing
references. New incoming heap references, host reference writes and restore
require a new trace. Foreign reference-bearing objects and globals disable
reuse while reachable. Serialize access to shared guest data across stores.

Allocation pressure and explicit inspection always trace current roots.
The walk follows guest references from
tables, globals, element segments, stacks, caught exceptions and pending
imports. Allocation listeners run after the new value reaches the operand
stack. A nested launch or restore also counts the globals and temporary
operands of each active initializer. The walk counts aliases and cycles
once and skips numeric array payloads.

The store keeps its instances alive. A plain exported array or struct keeps
its data and type information, with no back-reference to the whole instance.
A function reference or a host payload inside that graph can still retain
the instance. A value held only by the host stops counting against the
store until it comes back into the guest. Release host handles when their
owning request, UI or plugin ends. Use a fresh store for an independent
lifetime. See [WasmGC measurements](benchmarks/WASM_GC.md).

### Host globals and tables

`GlobalInstance` supplies the declared numeric zero or nullable reference
by default. Initialize non-null references with `init` before reading or
importing them. Indexed references need their defining module as the type
context. A constant can be initialized once before import. Use `set` for
subsequent updates to mutable globals. A rejected update leaves the original
value intact.

For a `TableInstance` with a non-nullable element type, use `set` to initialize
each initial slot before importing the table or reading its `refs` array.
A read of an uninitialized slot fails. Growth always initializes the new
slots with the supplied reference.

### Suspendable host imports

Imports are supplied in WebAssembly function-index order. For an import
whose signature names a guest struct or array by index, use the exact
`module.functionType(index)` declaration to preserve its type context.
Scalar signatures can be declared directly.

Supply a `HostImport` for a host callback or `provider.functionAddress(index)`
for direct guest calls inside one `Store`. Re-exports preserve the defining
instance and its type context. `Linker.defineInstance` also supports functions
from another store by entering that store through a suspendable host call.
Use `replaceNamespace = true` to publish a new export set for future links.
Existing instances keep their resolved functions and storage.

```kotlin
import io.heapy.kwasm.HostFunction
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType
import kotlinx.coroutines.delay

val lookup = HostImport(
    type = FuncType(
        params = listOf(ValType.I32),
        results = listOf(ValType.I32),
    ),
    fn = HostFunction { arguments ->
        delay(10) // parks the caller; no VM thread is blocked
        val key = (arguments.single() as Value.I32).v
        listOf(Value.I32(key + 1))
    },
)

val imports = ResolvedImports(functions = listOf(lookup))
```

Host exceptions propagate to the embedding caller. They are not guest traps
and must not be translated into guest-catchable failures unless the embedder
does so intentionally.

### Cooperative Core Threads

Decode with `ModuleFeatures(threads = true)`. The host supplies the spawn ABI
and chooses the entry functions. One coroutine executes the entire group.
Use the same `MemoryInstance` for repeated imports of a shared memory. Access
it from that executor, from a synchronous import, or after the group stops.
A borrowed buffer cannot survive growth, suspension or a handoff.

```kotlin
val threads = GuestThreads(quantum = 4096)
try {
    // This example module has a local shared memory, two exports and no start function.
    val root = Instance(threads.store, module, ResolvedImports())
    val a = threads.start(root, "consumer")
    val b = threads.start(root, "producer")
    check(threads.run() == ThreadProgress.Complete)
    println(threads.takeResult(a))
    println(threads.takeResult(b))
} finally {
    threads.store.cancel()
}
```

A host-supplied Store needs fuel and checkpoints. The quantum defaults to
16,384 source instructions regardless of fuel costs. Reduce it to lower
the maximum work between ready threads. They rotate in FIFO order. A bounded `run(turns)` may return `Ready`. On `Timer`, wait for the
reported interval or new work. `Deadlocked` means that only indefinite waits
remain. A suspended import parks the executor and exposes `InHostImport`.
An import can enqueue a local entry. The scheduler rejects recursive queue
changes from a clock or a lazy argument list, including during snapshot capture.
Collect results or cancel threads to release slots. A trap terminates the
offending thread, records its ID in `lastTrappedThread` and exits `run`.
The host decides whether to continue the remaining group.

Use `ThreadSnapshot.capture(threads)` at a stopped boundary, a fuel wait
or a pause. Restore the entire group with the same modules in instantiation
order and a linker that reconstructs the original aliases. Shared memory
is stored once. The image includes ready order, remaining turns, pending
waits, remaining durations and uncollected results. A GC object shared
by several modules keeps its identity and its allocating module's type
index, including while a caller is suspended inside an imported function.
A reference to a guest heap outside the captured group prevents capture.
Host calls and external
participants cannot be captured in this format. See the [transfer test](wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/ThreadTransfer.kt)
and the [four-worker guest](benchmarks/threads/README.md).
A solitary invocation can time out or be cancelled while waiting. Use the
scheduler to support notification and checkpointing of blocked threads.
Parallel execution and generic pthreads bindings are outside this profile.

### WASI Preview 1

Each `WasiPreview1` belongs to one instance. Use `wasi.instantiate` or bind
its imports through a linker and call `wasi.attach(instance)` before starting
the guest. Every operation checks the caller and uses that instance’s memory 0.
WASI exposes no filesystem until the host grants a preopen.

The default `random_get` source is cryptographically secure host entropy:
`SecureRandom` on JVM/Android, `SecRandomCopyBytes` on Apple targets, and
`/dev/urandom` on Linux. Supply a custom `WasiRandom` only when deterministic
testing or another embedder-managed source is required.

```kotlin
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.InMemoryFileSystem
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiPreopen
import io.heapy.kwasm.wasi.WasiPreview1
import io.heapy.kwasm.wasi.WasiProcessExit

suspend fun runWasi(wasmBytes: ByteArray): Pair<UInt, String> {
    val fileSystem = InMemoryFileSystem().apply {
        writeFile("input/message.txt", "hello".encodeToByteArray())
    }
    val stdout = BufferWasiOutput()
    val wasi = WasiPreview1(
        WasiConfig(
            arguments = listOf("guest.wasm"),
            preopens = listOf(
                WasiPreopen("/data", fileSystem.directory("input")),
            ),
            standardOutput = stdout,
        ),
    )
    val store = Store()
    val exitCode = try {
        val instance = wasi.instantiate(store, Module.decode(wasmBytes))
        instance.runStart()
        instance.invoke("_start")
        0u
    } catch (exit: WasiProcessExit) {
        exit.exitCode
    } finally {
        store.cancel()
        wasi.close()
    }
    return exitCode to stdout.text()
}
```

On JVM, `JvmFileSystem(hostRoot)` exposes a `java.nio.file.Path` as the same
kind of explicit directory capability. It canonicalizes the preopen root,
rejects absolute guest paths, normalizes `.`/`..` without allowing a climb
above the capability, and refuses symlink resolution outside that root,
including when creating a file through a linked directory.
On Apple and Linux targets, `NativeFileSystem(hostRoot)` resolves every guest
path component relative to an open directory descriptor with `openat` and
`O_NOFOLLOW`. It can create, inspect, read, and remove links, but requests to
follow one fail closed. Close the native root capability when its WASI instance
is discarded. The `commonMain` in-memory backend supports confined relative
symbolic links, hard links, stable inode identities, and deterministic
timestamps. Absolute guest paths or link targets, and any `..` traversal that
would climb above the granted directory, fail with `NOTCAPABLE`.

### Snapshots

For components, [capture the entire instance graph](wasm-wasi-components/README.md#runtime-boundaries)
with `ComponentInstance.captureSnapshot`. The Core API below handles a single
Core instance.

Portable snapshots require `StoreConfig(canonicalizeNaNs = true)` and may be
captured only at a defined suspension point: an observed explicit pause, a
fuel wait, or a suspended host import. `KwasmSnapshot.capture` refuses
incompatible configuration and `restore` verifies the exact module hash before
mutating runtime state.

Register host participants before capture or restore. Instance-local ids may
repeat across instances. A store-wide id applies to every instance and cannot
also be registered locally. Restore checks the complete set of ids and prepares
all participants before the first commit. A throwing commit poisons the store.
An instance-scoped participant receives a `HostRestoreTarget` with the pending
call and projected memory sizes. Use those sizes for address checks during
preparation. The live instance still has its original memory. Bind replay
state to the specific call with `isImportPending`.

Format 6 stores numeric WasmGC arrays as contiguous little-endian bytes at
their declared width. Restore reads directly into primitive storage. The
module supplies the element types. References still use graph IDs, so
sharing and cycles survive a round trip. Imported memories, tables and
globals are stored once per distinct binding. Bind the same indices to a
common object on restore, including imported exception tags. The codec
rejects different alias groups before calling host hooks. Older formats are rejected.
Restoring into a fresh store links the module and installs the saved state
without running its global initializers or applying active segments again.
Imported constants belong to the host. Restore checks exact numeric bits (including NaN payloads
and signed zeros) or reference identity and rejects a mismatch before applying state.
For an imported host object, rehydrate its key to the same target object.

For repeated captures, `KwasmSnapshot.captureInto(instance, buffer, offset)`
writes into an existing byte array and returns the byte count. Keep the
buffer exclusively available during capture. Use only the returned range.
A shorter snapshot leaves any old data beyond that range intact. If the
snapshot does not fit, the encoder raises `SnapshotStateException` without
writing to the buffer. Host callbacks can run before the size is known.

For files, `KwasmSnapshot.captureTo(instance) { bytes, offset, length -> … }`
delivers slices of at most 64 KiB and returns a `Long` byte count. Consume each
slice before returning and keep the guest unchanged. Discard partial output
if the sink fails. Pass a `SnapshotSource(size) { position, buffer, offset, length -> … }`
to `inspect` or `restore` for seekable input. Return the number of bytes read.
A whole file need not fit in a Kotlin array. Metadata still has an `Int` ceiling.

Format 6 records memory quotas in bytes. Flag 12 marks sparse memory.
Each logical byte length above 256 MiB precedes a u32 run count. Each run
stores its first 64 KiB block and block count as little-endian u64, then a
fill byte. Zero introduces one raw block, shortened to the remaining bytes
at the end. Nonzero fills cover only whole blocks. Omitted blocks read as
zero. The bound module supplies the guest page size. `SnapshotLimits` separately
caps run count (one million), logical bytes (4 GiB) and encoded file and
section bytes (1 GiB each). Raise the relevant limits on both hosts for
larger snapshots. Host participants see projected `Long` byte sizes.

The target store must be idle or poisoned with its lifetime job still active.
Cancelling an invocation leaves the store eligible for restore. Cancelling
the store itself requires a fresh target. Restore checks availability before
decoding host references and again around host commits. If a commit cancels
the store, earlier host effects can remain. Restore stops, poisons the store
and leaves the guest continuation uninstalled.

For ordinary guest calls, resume the instance that received the snapshot with
`instance.resume()`. A non-null `store.restoredHostProtocol` requires the matching
[host adapter](wasm-bindgen-runtime/RUNTIME_ABI.md#restoring-a-host-to-guest-call)
to complete the call. A sibling instance cannot capture or resume that work.
Starting a new invocation while a restored call is pending fails without
discarding the continuation. A snapshot with a pending host call requires a
local host binding at that index on restore. Resuming calls the binding again
with the saved arguments. Give external side effects an idempotency key or
save their completion in host state before replay.

`externref` values are host-owned. Supply `SnapshotHooks` to convert them to
portable keys and rehydrate them; capture/restore fails if any reference is
unresolved. Snapshot bytes are bounded and structurally checked, but they are
not signed or encrypted.

For [WASI snapshots](wasm-wasi/README.md), implement both `SnapshotHooks`
and `WasiSnapshotResourceHooks`. Bind the target with a fresh `WasiPreview1`
and use `KwasmSnapshot.restore(bytes, existingInstance, hooks)`. A parked
vector operation keeps its completed prefix. The in-flight host operation
can run again.

A [WASI HTTP service](wasm-wasi-components/README.md#transfer-between-requests)
can move between hosts after a response. Close the body, finish outstanding
guest work with `awaitIdle()` and capture the service. Restore binds the
same handler and policy in a fresh Store without replaying the last request.

## Bindgen and Gradle plugin

A shared interface is the boundary definition:

```kotlin
import io.heapy.kwasm.bindgen.WasmBoundary
import io.heapy.kwasm.bindgen.WasmExport

@WasmBoundary("example.greeter")
interface Greeter {
    @WasmExport("greet")
    suspend fun greet(name: String): String
}
```

The processor targets the documented scalar and serialization ABI. Its value
layout is described in [wasm-bindgen-api/ABI.md](wasm-bindgen-api/ABI.md).
On JVM and Native a generated host client can invoke a guest instance through
the same adapter. Prefer suspend functions for UI and event-loop hosts.

```kotlin
import io.heapy.kwasm.bindgen.runtime.asBindgenHostInvoker

suspend fun greet(instance: Instance): String {
    val client = GreeterHostClient(instance.asBindgenHostInvoker())
    return client.greet("Ada")
}
```

The versioned memory/export contract is documented in
[wasm-bindgen-runtime/RUNTIME_ABI.md](wasm-bindgen-runtime/RUNTIME_ABI.md).
Both directions are implemented. KSP emits real top-level Kotlin/Wasm
imports/exports and a routed guest dispatcher; the runtime invokes guest
exports through `Instance` and registers a host implementation through
caller-aware `begin`/`finish` imports. Variable-length results are retained in
a bounded, caller-scoped pending table and copied into guest memory exactly
once. Both linked binaries are decoded and checked for the exact function
signatures and wasm32 memory contract. Kotlin 2.5's `wasmJs` loader supplies
`intrinsics.memory`, while `wasmWasi` exports `memory`. The
[compiler tests](wasm-bindgen-runtime/KOTLIN_WASM_COMPATIBILITY.md) exercise
WASI, the Kotlin standard library, JSON round-trips, exception handling and
calls in both directions across the generated bindings.

Pending bindgen results are portable, bounded host-participant state. A
snapshot taken between `begin` and `finish` records each opaque call id, its
copied result bytes, caller association, and the next-id allocation sequence.
Before restoring, create a fresh registry with compatible limits, instantiate
the target, and call `registry.attach(target)`. Restoration binds the pending
entries only to that target instance, so `finish` remains caller-isolated and
consumes each result exactly once.

The participant payload is versioned and limited by `maxPendingCalls`,
`maxResultBytes`, and `maxPendingStateBytes`. Malformed, duplicate, oversized,
trailing, or foreign-caller state is rejected before the target registry is
mutated. Pending tables are registered per instance, so independent instances
in one store can be snapshotted without exposing or blocking one another.
Result bytes may contain application data; snapshot confidentiality and
integrity remain the embedder's responsibility.

The Gradle plugin ID is `io.heapy.kwasm`:

```kotlin
plugins {
    id("io.heapy.kwasm")
}

kwasm {
    guestProject.set(":guest")
    devMode.set(false)
}
```

`assembleKwasm` wires the guest Kotlin/Wasm build, applies KSP to relevant
guest compilations, collects generated bindings deterministically, and embeds
the selected `.wasm` output in the host resources.

Development reload uses Gradle's continuous-build lifecycle:

```kotlin
kwasm {
    guestProject.set(":guest")
    devMode.set(true)
}
```

```shell
./gradlew kwasmDevReload --continuous
```

The task directly tracks the linked `guestPath` `.wasm` as well as the guest
compilation graph. Gradle rebuilds after source or artifact changes, coalesces
file notifications using its continuous-build quiet period, and owns Ctrl-C,
Ctrl-D, and Tooling API cancellation. The quiet period is 250 ms by default;
override it for a run with, for example,
`-Dorg.gradle.continuous.quietperiod=500`.

Each iteration snapshots only a stable guest file, atomically replaces the
generated resource, and then atomically replaces
`build/generated/kwasm/reload/reload.properties`. The manifest is the commit
marker and contains the resource path, byte size, and SHA-256. Directory
watching, debounce, and cancellation follow Gradle's supported continuous-build
semantics rather than a plugin-owned background thread. Atomic moves are used
when the output file system supports them. On file systems that reject
`ATOMIC_MOVE`, kwasm falls back to a same-directory replace, whose atomicity is
file-system dependent. Reload consumers should verify the manifest size and
SHA-256 and retry on a mismatch, since a later iteration can advance the
resource while an earlier manifest is being consumed.

## Security model

kwasm treats guest bytes as untrusted and host code as trusted. Decoder,
validator, execution, and snapshot limits are part of the embedding contract,
not optional tuning. A safe deployment should set all of the following:

- conservative `ModuleValidationLimits`;
- `ExecutionLimits`, fuel, and a short checkpoint interval;
- a wall-clock deadline using coroutine cancellation;
- only the exact imports and WASI capabilities the guest needs;
- bounded snapshot limits and authenticated snapshot storage;
- independent limits on host imports, because trusted host code executes with
  the host application's authority.

**In-process execution is not hard CPU or tenant isolation.** Checkpoints are
cooperative, memory allocations consume the host process, and a runtime or host
import bug can affect the containing application. For hostile or mutually
untrusted tenants, run each guest in a disposable worker process or container.
The supervisor should enforce OS-level CPU, address-space, file-descriptor,
process-count, filesystem, and network limits; hold secrets outside the
worker; apply a hard wall-clock kill; and treat worker termination as an
expected failure mode. Coroutine cancellation and fuel remain useful inside
that boundary, but they do not replace it.

See [SECURITY.md](SECURITY.md) for the full threat model, reporting process,
snapshot guidance, and version-support policy.

## License

Copyright 2026 kwasm contributors. Licensed under the
[Apache License, Version 2.0](LICENSE).
