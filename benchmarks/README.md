# kwasm performance suite

[Execution measurements](EXECUTION.md) compare module reuse, interpreter
changes and real Kotlin/WASI calls on JVM and Native.
The [Core 3.0 comparison](CORE-3.0.md) covers scalar guests, startup, peak
memory and the main regression checks. Separate studies isolate
[SIMD storage and fusion](SIMD.md), [platform kernels](vector-study/)
and [Memory64 page storage](MEMORY64.md).

This module supplies the evidence and gates for `TCK-9`, `SUSP-5`, `SNAP-6`,
and the measurable parts of `NFR-1`. JVM and host Kotlin/Native benchmarks
use `org.jetbrains.kotlinx.benchmark` and report average wall time in `ms/op`.
The `benchmark` entry in the [Gradle version catalog](../gradle/libs.versions.toml)
sets the version for both the plugin and the runtime.

No performance number is claimed from a checked-in placeholder. CI creates
the external-comparison report from both runtimes in the same benchmark run
and preserves the raw and normalized evidence.

## Workloads

The [register VM study](REGISTER_STUDY.md) crosses accumulator forwarding
with expanded SSA-based superinstructions. Its separate driver checks
the same guest binaries against single stepping on JVM and Native before
measuring cold and warm execution, resident memory and code size.

The separate [WasmGC profile](WASM_GC.md) exercises array allocation, reads,
writes, copying, mixed struct creation, snapshot capture, restore and full
round trips. Run `./gradlew :benchmarks:jvmWasmGcBenchmark` or the matching
host Native task, such as `:benchmarks:macosArm64WasmGcBenchmark`.

The [module reuse profile](src/commonMain/kotlin/io/heapy/kwasm/benchmarks/ModuleReuseBenchmark.kt)
uses previously decoded guests. Run
`./gradlew :benchmarks:jvmModuleReuseBenchmark` and
`./gradlew :benchmarks:macosArm64ModuleReuseBenchmark` separately. The
export cases instantiate one function under one or 1,024 names and resolve
the last name. The execution cases sum 4,096 distinct guest functions per
operation. `firstExecution` includes instantiation and store cancellation.
`repeatedExecution` uses one warm instance. `alternatingStores` switches
between two warmed stores sharing a single module after every operation.

To check the same pattern on linked Kotlin/WASI code, run
`./gradlew :bindgen-runtime:jvmTest --tests '*KotlinWasmCompilerCompatibilityTest*' -Pkwasm.guestCodeSamples=5`.
Replace `jvmTest` with `macosArm64Test` on Apple Silicon or `linuxX64Test` on Linux.
A positive sample count selects the **release** test binary on Native hosts.
Ordinary tests still use debug binaries. Compare only matching
`KWASM_GUEST_PROGRAM` hashes and host builds. Each `KWASM_GUEST_EXECUTION` row
times `startUnitTests` in microseconds on a fresh instance, after running a
second instance, and on an immediate repeat. Decoding, linking, starting and
checking the guest's output are outside the timer.
`KWASM_GUEST_LIMIT` reports a separate fresh run with a 256 MiB WasmGC
quota. Trace counters include initialization and the test suite. Compare
the number of graph visits, since this row has only one timing sample.

After timing, three runs use a fixed clock and seeded random input. The
single-step reference counts every source instruction and function entry.
Both unit-cost and unmetered runs must match its output, memory bytes, table
sizes and WasmGC statistics. The two metered runs must also agree on fuel.
`KWASM_GUEST_PARITY` reports the ten most frequent opcodes and function indices.
Prefixed opcodes use the IR encoding with the prefix in the low byte.
Entry counts include imports. Profile hot functions separately for time spent.

For interpreter changes run `./gradlew :benchmarks:jvmDispatchBenchmark
:benchmarks:macosArm64DispatchBenchmark --no-parallel` on an idle Apple
silicon host. The profile covers mixed numeric types, local transfers, WasmGC
reads and allocations, and calls across 4,096 functions. Compare each workload
separately. A warm loop can hide higher lowering costs on first invocation.

The `guestCalls` profile forwards all four scalar types 4,096 times per
invocation through direct, indirect and reference calls and their tail variants.
The loop, forwarding function signature and leaf computation are identical.
Run `./gradlew :benchmarks:jvmGuestCallsBenchmark :benchmarks:macosArm64GuestCallsBenchmark --no-parallel`.

The `guestExceptions` profile sums 1,024 values through `try_table` using
ordinary returns, a throw in the handler's frame or a throw in its callee.
Run `./gradlew :benchmarks:jvmGuestExceptionsBenchmark :benchmarks:macosArm64GuestExceptionsBenchmark --no-parallel`.

Run `./gradlew :benchmarks:jvmResourcesBenchmark :benchmarks:macosArm64ResourcesBenchmark --no-parallel`
for storage and host boundaries. Each growth case allocates a fresh memory and
reaches 32 pages in one step or 32 single-page steps. The copy case moves one
overlapping MiB in a guest. Boundary cases make one or 32 numeric imports per
guest invocation with an empty heap or 4,096 live linked structs. The finite
quota is 256 KiB. Setup verifies graph size and guest results outside the timer.

The `i32ExpressionPlan` profile also measures extraction of three byte
fields from each of 250,000 changing words. Setup checks the sum against
95,641,848. Run `./gradlew :benchmarks:jvmI32ExpressionPlanBenchmark`
or substitute a host Native target for `jvm`. The `optimizationStudy`
profile covers the recursive, rotate/xor and JSON workloads separately.

The default profile contains:

- recursive `fib(35)` inside a decoded kwasm guest;
- a guest SHA-256 compression-style rotate/xor/add loop (16,384 rounds);
- a guest JSON structural parser over a fixed 253-byte document;
- host-to-guest, guest-to-host immediate, and genuinely suspending
  (`yield`) call boundaries;
- warm decode + validate + instantiate of an exactly 5 MiB module;
- snapshot encode and restore with exactly 1,024 Wasm pages (64 MiB).

The JSON workload is a small deterministic Wasm parser generated from WAT so
the same bytes run on JVM and Native. The Kotlin/Wasm compatibility fixture is
not silently reused: it is a generated test executable whose test-runner and
WASI startup dominate a JSON microbenchmark. A dedicated exported
Kotlin/Wasm JSON fixture can be added later as a separately labelled workload.

Each compute workload also has a
`CheckpointMode.CompiledOutEquivalent` row. That explicit benchmark-only
mode inlines the same IR loop with the per-instruction countdown compiled
out. It also suppresses checkpoints on calls and loop backedges.
It is unsafe for production because cancellation, pausing, snapshots, and
fuel depend on checkpoints.

### What the numeric workloads measure

The [register VM](../wasm-core/EXECUTION.md#ssa-and-register-execution) runs
bounded scalar functions and loops on scratch arrays shared by one store.
Both checkpoint modes can use a plan. The cache statistics report admitted
programs, code bytes, source position bytes and shared scratch bytes separately.

For example, consider this part of an arithmetic loop:

```wat
local.get 0
local.get 1
i32.const 3
i32.rotr
i32.xor
local.set 0
```

The [executor](../wasm-core/src/wasm/core/RegisterExecution.kt) can compute
`slot[0] = slot[0] xor slot[1].rotateRight(3)` in one dispatch. Both
operators are pure and neither can trap. The plan still accounts for the
original instruction count and the peak of three operands. A pending
pause at the next loop back edge must expose the original branch and
the updated locals. See [the arithmetic tests](../wasm-core/test/wasm/core/I32ArithmeticTest.kt)
for comparisons against the ordinary interpreter.

The XOR row also encodes the rotation and second input register.
Two independent constant rotations feeding one pure binary operation can
share a row. An incoming edge to the consumer keeps the operations separate.
A load or store checks the live memory size before touching a slot or byte.
On failure the interpreter reports the trap at the original instruction.

For wrapping addition, multiplication, AND, OR and XOR, the planner can
also use that instruction for `(a op b) op constant`. Associativity lets
it compute the right side first. Subtraction, shifts and mixed operators
retain their original grouping. On JVM and Native a constant unsigned
shift followed by a constant AND mask can use one row. The original slot
number and the low five bits of the shift share an operand, leaving room
for an arbitrary 32-bit mask.

The workloads exercise different parts of this path.

- The rotate/xor/add loop benefits from combining arithmetic operations.
- `mixedI64F32F64` combines memory operations, conversions, rotations and
  floating-point arithmetic. Check the raw-bit checksum on both hosts.
- Recursive Fibonacci still makes every recursive call. An eligible
  self-call saves a return position and advances to the next group of
  slots. A fused argument goes directly into the callee's first slot.
  If the call must pause or exceeds scratch space, the executor rebuilds
  the ordinary frames with the argument on the caller's stack.
- `localTransferCheckpointEnabled` reuses a prepared instance. Its repeated
  local copies expose copy elimination, so this workload measures the
  remaining loop and branch costs. `firstInvokeCheckpointEnabled` creates
  a store and instance and includes plan construction.

For an end-to-end speedup, compare the same enabled workload on both
revisions. Divide the earlier time by the later time for each workload,
then take the geometric mean across workloads. Keep the individual
ratios visible, especially for recursion. The checkpoint comparison
measures the cost of supporting pauses within one revision.

### Reusing a decoded module

The module now builds a private name index once. `Module.export` and
`Instance.export` return immutable declarations. Each instance still owns
its bindings, so the index can be shared across stores without sharing
mutable guest state.

These are medians of three paired runs of `moduleReuse` on macOS ARM64,
in **microseconds per instance**. Both builds contain the WasmGC and
integer changes. The baseline built the index on every instantiation.
The measurements use Corretto 17.0.21.1 and Kotlin/Native 2.5.0 release
builds, with three warmups and five 300 ms measurements. JMH used two
forks. Run order was baseline–new, new–baseline, baseline–new.

| Export names | JVM baseline | JVM new | Native baseline | Native new |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 0.741 | 0.728 | 1.382 | 1.317 |
| 1,024 | 8.971 | 0.736 | 23.678 | 1.288 |

Building the index once matters most when the same module serves many
requests. The benchmark excludes decoding and guest execution. The
1,024 names all refer to one function so that extra function definitions
and code do not affect the comparison.

### Local Native comparison

The following macOS ARM64 release timings compare `10cb860` with the
updated runtime using the same two benchmark profiles and guest programs.
Each value is the median of three runs in milliseconds per operation,
with three warmups and five measured iterations per run. Run order was
baseline–new, new–baseline, baseline–new. These figures include all
interpreter changes in the series. Linux compatibility tests ran in
the background. Use the profiles above to repeat the comparison.

| Guest | Baseline | Updated | Change in time |
| --- | ---: | ---: | ---: |
| `depth2` | 0.7913 | 0.6893 | −12.9% |
| `depth3` | 0.7974 | 0.6621 | −17.0% |
| `fields` | 7.7095 | 4.7148 | −38.8% |
| `fib35CheckpointEnabled` | 323.3154 | 286.8975 | −11.3% |
| `jsonParseCheckpointEnabled` | 0.0134 | 0.0114 | −14.8% |
| `sha256LoopCheckpointEnabled` | 0.6360 | 0.5399 | −15.1% |

### Local JVM comparison

These paired measurements compare the same `10cb860` revision with the
updated runtime on macOS ARM64 using Corretto 17.0.21.1. Each pair ran the
same guest on both builds in separate JVMs with a 256 MiB initial heap
and a 1 GiB maximum. Each process checked every result, warmed up for
seven batches and reported the median wall time over eleven more. The
table shows the median across processes, in milliseconds per operation.
The last column counts pairs in which the updated build took less time.

| Guest | Baseline | Updated | Change in time | Faster pairs |
| --- | ---: | ---: | ---: | ---: |
| `depth2` | 0.39441 | 0.33287 | −15.6% | 16/16 |
| `depth3` | 0.41289 | 0.32802 | −20.6% | 16/16 |
| `fields` | 3.92674 | 3.19866 | −18.5% | 16/16 |
| CoreMark | 211.83221 | 168.24773 | −20.6% | 13/16 |
| `fib35CheckpointEnabled` | 174.61035 | 168.87831 | −3.3% | 12/16 |
| `jsonParseCheckpointEnabled` | 0.006648 | 0.006162 | −7.3% | 13/16 |
| `sha256LoopCheckpointEnabled` | 0.29560 | 0.26597 | −10.0% | 14/16 |
| `firstInvokeCheckpointEnabled` | 0.003023 | 0.003217 | +6.4% | 1/16 |
| `localTransferCheckpointEnabled` | 0.41546 | 0.45237 | +8.9% | 1/16 |

Each workload ran in 16 pairs, for a total of 288 JVMs. The first eight
pairs followed `AB BA BA AB BA AB AB BA` (A is the baseline). The second
eight reversed the labels. A Linux compatibility test ran in the
background during part of the first series.

Two workloads regressed in 15 of 16 pairs. A fresh store, instantiation
and first invocation together took about 0.19 µs longer despite a drop
in median allocations from 19,392 to 19,248 bytes. The local-transfer
loop took 8.9% longer even on a prepared instance. It repeatedly copies
between two locals with little arithmetic for the planner to combine.

The short arithmetic loops are sensitive to JVM compilation. An earlier
implementation added a distinct opcode for pairs and expanded the arithmetic
loop twice. Its median time increased by 58.6% on `depth2` and 57.4% on
`depth3` relative to the original build. With one arithmetic loop and a
packed operand the updated build was faster in all 16 pairs on both
workloads. These timings cover all the runtime changes. The
[WasmGC comparison](WASM_GC.md) uses a separate baseline to isolate
storage and snapshot costs.

## Measurement methodology

JVM performance gates use five forks. The short `dispatch`, `wasmGc`,
`moduleReuse`, `resources`, `guestCalls` and `guestExceptions` profiles use
two. The JVM JIT can settle into different
stable states across processes, so a single fork samples only one of them.
Measured across byte-identical jars on an
Apple-silicon laptop, the run-to-run spread was 7.1% on the SHA workload and
5.7% on JSON — wider than the 5% `SUSP-5` budget and comparable to the 10%
self-history threshold. At one fork neither gate could resolve its own limit.
JVM smoke profiles use zero forks to check wiring. Measured Native profiles
use a separate process per benchmark.

The `resolvable` flag records whether each interval is entirely on one
side of the limit. The gate still applies the threshold to the measured
ratio. For independent measurements, the tool combines relative errors
in quadrature. It then multiplies the resulting relative half-width by
the measured ratio to compare it with the distance to the threshold.

For example, a 1.20 time ratio with 8.5% relative uncertainty gives a
20% regression with a half-width of 10.2 percentage points. The interval
includes the 10% limit, so this row fails the gate with `resolvable=false`.
The report keeps the relative fields and also shows the half-width in
`uncertaintyPercentagePoints` or `geomeanUncertaintyPercentagePoints`.
If the benchmark supplies no usable error estimate, the normalizer omits
`scoreErrorMsPerOp` and the affected intervals are null. The flag is then
false. An explicit error of zero remains a valid measurement.

The self-history gate computes the percentage change from the decimal
scores in the report. An exact tie with the threshold passes. For example,
a change from 100 ms to 110 ms is exactly 10% and passes a 10% limit.

When comparing two builds by hand, measure both in one session and alternate
the order. If a change flips sign when the order is reversed, check for
changes in machine load before attributing the difference to the code.

## Running and gating

Run the JVM suite and produce normalized, machine-readable evidence:

```shell
./gradlew :benchmarks:jvmBenchmark :benchmarks:normalizeJvmBenchmark
```

Run the strict gate:

```shell
./gradlew :benchmarks:jvmPerformanceGate \
  -Pkwasm.benchmark.baseline=/path/to/previous-jvm.json
```

Host Native task names follow the target, for example:

```shell
./gradlew :benchmarks:macosArm64Benchmark \
  :benchmarks:macosArm64PerformanceGate
```

Raw reports are written below timestamped directories at
`benchmarks/build/reports/benchmarks/main/<timestamp>/`. The normalization
task selects the report produced by the latest benchmark run. Normalized
history records and gate reports are written below
`benchmarks/build/performance/`.

Gradle runs one measurement task at a time within a build across JVM and
Native profiles. Every invocation must write a fresh, nonempty JSON report,
including when Gradle reuses a configuration and its timestamped directory.
A JMH lock conflict with another process fails the task.

The local gate enforces the following limits.

- `SUSP-5`: geomean(enabled / compiled-out-equivalent) ≤ 1.05 across fib,
  SHA, JSON, and host-to-guest workloads;
- `NFR-1` JVM startup: 5 MiB decode + validate + instantiate ≤ 150 ms;
- self-history: no row regresses by more than 10% by default (override with
  `kwasm.benchmark.maxRegressionPercent`).

The hosted Performance workflow reports checkpoint overhead as advisory
on shared runners. Locally the same setting is available with
`-Pkwasm.benchmark.enforceCheckpointOverhead=false`.

To investigate a close checkpoint result, run
`python3 scripts/measure_benchmark_history.py jvm --checkpoints` in one
checkout on a quiet machine. Substitute `macosArm64` or `linuxX64` for Native.
This measures the same four pairs in [balanced order](baselines/README.md),
A with checkpoints compiled out and B enabled. It starts eight processes per
mode and workload, 64 total. JMH runs with `-Xbatch`. The command applies
the same 5% threshold and saves the raw rounds, means and gate under
`benchmarks/build/performance/checkpoints/<target>/<UTC time>/`.

For a same-runner comparison on GitHub, dispatch the Performance workflow on
the candidate branch with `compare_with_main` selected. Each runner builds
the same `main` commit and the candidate after checking that the benchmark
sources, profiles, and upstream lock match. The workflow retains both commit
IDs and the raw reports. On every target, run eight pairs of processes per
workload in [balanced order](baselines/README.md). Each pair measures the
same workload on both versions. All sixteen processes finish one workload
before the next one starts. The paired JMH profiles use foreground JIT
compilation (`-Xbatch`). The external comparison and the default workflow
keep their usual settings.

Each workload's uncertainty uses the spread of its eight process means per
version. Raw reports are saved under
`benchmarks/build/performance/history/<target>/rounds/`. The 10%
regression limit applies to every shared workload on all three platforms.
Inspect the intervals when a comparison is close to the limit.

A supplied baseline must be a normalized kwasm report for the same target
with every required workload. Removing previously measured rows is an error.
Extra measurements in the current report appear under `newBenchmarks`.

If no history file is supplied, self-history is reported as `bootstrap`, not
as passing. The 1 GiB/s `SNAP-6` encode target is always calculated and
reported. It is advisory because `SNAP-6` is a SHOULD; use
`-Pkwasm.benchmark.enforceSnapshotTarget=true` to make it fatal. The
cross-platform harness has no comparable peak-allocation counter, so the
`SNAP-6` memory-overhead clause is reported as `not-measured` rather than
guessed. Consequently the top-level report remains `partial` even when every
currently active fatal gate passes; a green workflow is not represented as
proof of every performance clause.

Run the deterministic gate-tool tests without executing benchmarks:

```shell
./gradlew :benchmarks:performanceGateToolTest
```

## CoreMark and external runtimes

No third-party benchmark binary is vendored. Repositories and immutable
commits for Sightglass methodology, EEMBC CoreMark, Chasm, Chicory, and
Wasmtime are in `upstreams.lock.json`. EEMBC distributes CoreMark under
Apache-2.0 together with its acceptable-use and result-disclosure terms. The
comparison uses the exact `coremark.wasm` fixture from the locked Chasm
release. Gradle passes the catalog version to the reporting tool. A mismatch
with the release in the lock file fails extraction, as does a different
fixture checksum.
The fixture normally calibrates a different iteration count for each runtime,
which is not comparable as wall time. The paired harness instead writes the
same 100 iterations into both instances and supplies a deterministic 10-second
guest clock interval. The guest score remains a checksum/validity assertion;
`kotlinx-benchmark` measures the real wall time for the identical fixed work.

Download just the pinned Wasm fixture. The script rechecks the SHA-256 of
the cached bytes on each invocation and leaves local Chasm checkouts alone.

```shell
export KWASM_COREMARK_WASM="$(scripts/prepare-benchmark-upstreams.sh)"
```

With that variable set, the benchmark tests compare single stepping,
metered register execution and unmetered register execution. They verify
the guest score, all linear memory bytes and the fuel charged by both
metered modes. Run this check before interpreting changes in wall time.

```shell
./gradlew :benchmarks:jvmTest :benchmarks:macosArm64Test
```

The external profile times the same guest without fuel (`coreMarkWasm`) and
with one unit per source instruction (`coreMarkUnitFuel`). Each has its own
store, memory and virtual clock.

```shell
KWASM_COREMARK_WASM=/absolute/path/coremark.wasm \
KWASM_COREMARK_EXPORT=run \
./gradlew :benchmarks:jvmExternalBenchmark :benchmarks:macosArm64ExternalBenchmark
```

For the NFR-1 comparison, `externalComparison` runs kwasm and the pinned
Chasm KMP interpreter against the same module bytes and arguments in one
process. It covers fib(35), SHA, JSON, and CoreMark on JVM and every declared
Native benchmark target. The report task verifies the CoreMark checksum and
fixed iteration count, then records both scores, benchmark names, target,
machine, command, UTC timestamp, and Chasm commit. Schema v2 rejects older
self-calibrated CoreMark reports:

```shell
./gradlew :benchmarks:jvmExternalComparisonReport

./gradlew :benchmarks:jvmPerformanceGate \
  -Pkwasm.benchmark.externalComparisons=benchmarks/build/performance/external-comparisons-jvm.json
```

Replace `jvm` with `macosArm64`, `linuxArm64`, or `linuxX64` for
the per-target Native tasks. Same-target Chasm rows for all four workloads
activate the fatal `NFR-1` ≤2.5× geomean gate. A partial set is reported as
`partial` and is not treated as proof. Missing records remain `unmeasured`;
they never become a zero, synthetic baseline, or pass. The schema still
accepts separately collected Chicory interpreter/compiler rows as
informational JVM context.

For comparable runs, use an idle dedicated runner, fixed power/performance
settings, the same commit and benchmark profile, and preserve the raw report,
machine description, command, and timestamp. This follows the core
same-machine principle of the
[Sightglass methodology](https://github.com/bytecodealliance/sightglass).

## Wasmtime compiled reference

Wasmtime is intentionally measured in a separate informational profile. It is
an optimizing JIT reference, not an interpreter peer, so its ratios never feed
the Chasm `NFR-1` gate or the self-history gate. The pinned Wasmtime 45.0.0 C
API release is configured explicitly for Cranelift with speed optimization.
The runner compiles and instantiates each module before warm measurement,
uses the same generated fib/SHA/JSON bytes and fixed-work CoreMark contract,
and validates every result. Engine initialization and per-module
compile/instantiate latency are recorded separately from warm `ms/op`.
The tiny JSON row includes each runtime's checked public host-call boundary;
for Kwasm that also includes its suspending API's `runBlocking` bridge.
The report also records the deliberate semantic asymmetry: Kwasm uses
production `CheckpointMode.Enabled`, while Wasmtime fuel metering is disabled.
That makes this a compiled ceiling, not an overhead-equivalence claim.

Prepare the checksum-pinned runner and fixtures, then create the report:

```shell
export KWASM_COREMARK_WASM="$(scripts/prepare-benchmark-upstreams.sh)"
export KWASM_WASMTIME_REFERENCE_RUNNER="$(scripts/prepare-wasmtime-reference.sh)"

./gradlew :benchmarks:jvmCompiledReferenceReport
```

Replace `jvm` with `macosArm64`, `linuxArm64`, or `linuxX64` on the matching
host. The task first completes all kwasm samples and only then starts
Wasmtime, preventing the two measurements from competing for the machine.
Raw and normalized evidence is written to
`benchmarks/build/performance/compiled-reference-*.json` and conforms to
`baselines/compiled-reference.schema.json`. Its explicit `informational: true`
and `gateStatus: not-a-gate` fields make accidental gate consumption visible.

## Native image

The performance workflow separately builds the real JVM smoke application
with GraalVM `native-image --no-fallback` and executes it. JMH itself is not
used as the native-image proof because its reflective discovery machinery
would test JMH configuration rather than kwasm's zero-reflection runtime.

## iOS incremental footprint

`NFR-2` is enforced with two application-style Kotlin/Native release
frameworks and two final iOS arm64 Mach-O executables:

- the baseline executes a real `runBlocking`/`yield` path, so Kotlin and
  `kotlinx.coroutines` are present in both outputs;
- the core probe internally decodes, validates, instantiates, and executes a
  Wasm function returning `i32.const 42`;
- `:core` is an implementation dependency, not exported through the
  Objective-C API;
- both release frameworks use Kotlin/Native `smallBinary=true` and
  `latin1Strings=true`;
- both final executables use linker dead-code elimination and are stripped
  before their byte sizes are compared.

Run the macOS/Xcode-only gate with:

```shell
bash scripts/verify-ios-core-footprint.sh
```

The machine-readable evidence is written to
`build/ios-footprint/report.json`. The gate requires the core executable minus
the baseline executable to be at most 1,500,000 bytes.
