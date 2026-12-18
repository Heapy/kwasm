# WasmGC on JVM and Kotlin/Native

## Running the measurements

Run the host targets sequentially on an otherwise idle machine. Substitute
`linuxX64` or `linuxArm64` for `macosArm64` on Linux.

```sh
./gradlew --max-workers=1 :benchmarks:jvmWasmGcBenchmark
./gradlew --max-workers=1 :benchmarks:macosArm64WasmGcBenchmark
```

The [guest programs and harness](src/commonMain/kotlin/io/heapy/kwasm/benchmarks/WasmGcBenchmark.kt)
live in the separate `wasmGc` profile. The default performance gate keeps
its existing workload mix. The profile writes JSON under
`benchmarks/build/reports/benchmarks/wasmGc/`. Each target uses three warmups
and five 300 ms measurements. JMH runs two forks per benchmark. Native
runs a release binary in a separate process per benchmark and requests GC
after each iteration.

One operation includes the host call and the guest work below. Module
decoding and preparation of the parked source are outside the timed region.

| Workload | Work per operation |
| --- | --- |
| `arrayNewI32`, `arrayNewI8` | Allocate a zero-filled 65,536-element array and return its length |
| `arrayReadI32` | Read 4,096 elements and return the sum |
| `arrayWriteI32` | Write 4,096 indices and read back the last value |
| `arrayCopyI32` | Copy 65,536 elements between two arrays and read back the last value |
| `structNewMixed` | Construct 1,024 objects with five references and two integers, then read a field |
| `snapshotCapture` | Serialize a parked import and a 65,536-element i32 array holding consecutive integers |
| `snapshotRestore` | Restore pre-encoded bytes in a fresh store, replay the import and resume to 65,535 |
| `snapshotRoundTrip` | Capture, restore, replay and resume in one operation |

## Local measurements

These are medians of three benchmark runs per build on the same Apple
silicon Mac running macOS 27.2.1, with JMH 1.37 on Corretto 17.0.21.1
and Kotlin/Native 2.5.0 in release mode. The baseline uses `10cb860` with
the 16 pending fixes and the same benchmark guests, before the WasmGC
changes. Run order was baseline–new, new–baseline, baseline–new. Times
are microseconds per operation. Ratios use the unrounded medians.

| Workload | JVM baseline | JVM new | Speedup | Native baseline | Native new | Speedup |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `arrayNewI32` | 67.59 | 2.01 | 33.61× | 924.10 | 7.46 | 123.83× |
| `arrayNewI8` | 67.03 | 1.01 | 66.69× | 921.38 | 2.92 | 316.05× |
| `arrayReadI32` | 428.09 | 394.59 | 1.08× | 1,396.51 | 1,126.11 | 1.24× |
| `arrayWriteI32` | 410.49 | 370.31 | 1.11× | 1,385.57 | 1,077.86 | 1.29× |
| `arrayCopyI32` | 105.66 | 4.16 | 25.41× | 778.72 | 5.42 | 143.61× |
| `structNewMixed` | 333.53 | 275.38 | 1.21× | 1,126.23 | 681.81 | 1.65× |
| `snapshotCapture` | 457.33 | 38.41 | 11.91× | 2,233.63 | 75.25 | 29.68× |
| `snapshotRestore` | 551.50 | 31.14 | 17.71× | 5,000.32 | 76.09 | 65.72× |
| `snapshotRoundTrip` | 1,043.77 | 70.43 | 14.82× | 6,793.20 | 158.22 | 42.93× |

Zero-initialized primitive storage and bulk copies benefit most. Element
loops still pay interpreter dispatch costs. Some compiler and Linux
verification work ran in the background on this host. Treat small
differences with caution. These local observations do not set release
thresholds or predict end-to-end application speedups.

Across the three runs, the updated round trip ranged from 70.36 to
70.88 µs on JVM and 153.79 to 159.82 µs on Native. The
[command transfer test](../README.md#run-a-kotlin-script-as-a-wasi-command)
also restores a production-linked Kotlin/WASI program with both arrays
and structs. It checks bytes, live object counts and output independently
of these timings.

## JVM allocations per operation

Run `./gradlew :benchmarks:jvmWasmGcProbe` to repeat the allocation and
exported-reference diagnostics. On a JVM with thread allocation counters
the probe uses the same nine workloads. After 512 warmup operations it
reports the median of nine batches of eight operations. Each value covers
temporary allocations on the calling thread, including coroutine and host
overhead. Work on other threads is excluded. The table shows medians across
five fresh JVMs per build. With only 40 warmups the mixed-struct allocation
count varied by up to 65,600 bytes between JVMs. At 512 warmups the updated
build ranged from 140,440 to 140,544 bytes for that workload.

| Bytes allocated per operation on Corretto 17 | Baseline | New |
| --- | ---: | ---: |
| `arrayNewI32` | 263,624 | 263,616 |
| `arrayNewI8` | 263,624 | 67,008 |
| `arrayReadI32` | 1,280 | 1,280 |
| `arrayWriteI32` | 66,816 | 1,280 |
| `arrayCopyI32` | 1,256 | 1,256 |
| `structNewMixed` | 263,256 | 140,544 |
| `snapshotCapture` | 1,380,096 | 266,856 |
| `snapshotRestore` | 2,178,936 | 275,744 |
| `snapshotRoundTrip` | 3,558,344 | 542,184 |

The old zero-filled i32 array stored compressed references to one shared
value. Its initial allocation was close to that of an `IntArray`. The
4,096 writes allocated 65,536 extra bytes in the baseline, consistent
with one 16-byte object per write. The new write loop allocates as much
as the read loop.

## Kotlin/Wasm allocation profile

Run the linked Kotlin/WASI compatibility guest with allocation observation
enabled. Inspect the `system-out` element in each
`wasm-bindgen-runtime/build/test-results/*Test/*CompatibilityTest*.xml`.
Use `KWASM_PROFILE_GUEST_HEAP=true bash scripts/verify-kotlin-wasm-compiler-compatibility.sh`
for both compiler versions and exception encodings.

```sh
./gradlew -Pkwasm.profileGuestHeap=true :bindgen-runtime:jvmTest :bindgen-runtime:macosArm64Test
```

The guest runs its Kotlin tests, collections, recursion, JSON, exception
handlers, generated host imports and guest exports. The optional
`ExecutionListener` counts allocations during initialization and execution.
It groups reference types by physical storage and does not retain guest
objects. Profiling adds work and is disabled for timing runs.

One Kotlin 2.5.0 run with standardized exceptions produced the following
counts on both JVM and macOS ARM64. Exact totals can vary with guest test
output. The most common field order also led on Kotlin 2.4.21.

| Observation | Count |
| --- | ---: |
| Structs | 7,367 |
| Structs mixing references and numbers | 5,579 |
| Reference fields / all fields | 37,819 / 50,993 |
| `ref ref ref i32 ref i32 ref` | 1,608 |
| `ref ref ref i32 ref` | 942 |
| `ref ref i32 i32 i64 i32 ref ref` | 906 |
| Arrays | 2,680 |
| i16 / reference / i8 / i64 / i32 arrays | 984 / 618 / 536 / 511 / 31 |

This mix motivated a shared layout per declared struct type. Numeric fields
use raw words and reference fields occupy a separate array. Empty sides
need no backing storage. The layout lists reference indices in declaration
order so tracing can skip all scalar fields. Packed array elements use their
declared width. Floating-point elements keep raw bits until a portable
snapshot canonicalizes NaNs.

## One million elements on HotSpot

The probe used JDK 17 with compressed references. It measured the element
container, its backing array and every distinct boxed element once with
`Instrumentation.getObjectSize`. The table excludes the outer guest object,
the VM, transient allocations, allocator overhead and GC pause time. Each
write stored zero through a guest `array.set` instruction. Snapshot sizes
include the entire suspended guest and its pending host import.

| Bytes | Boxed i32 or i8 | Primitive i32 | Primitive i8 |
| --- | ---: | ---: | ---: |
| After `array.new_default` | 4,000,056 | 4,000,048 | 1,000,048 |
| After writing every element | 20,000,040 | 4,000,048 | 1,000,048 |
| After restoring the default array | 20,861,992 | 4,000,048 | 1,000,048 |
| Encoded snapshot | 5,000,308 | 4,000,324 | 1,000,324 |

The old default array shared one box. Writes and restore created one box
per element, and the restored list had capacity 1,215,487. These numbers
describe this host and fixture. The store uses a separate
[logical charge model](../README.md#wasmgc-memory-and-reference-lifetime).

## Exported references

On the JVM and macOS ARM64, a lifetime probe kept a four-element i32
array exported by a guest with 256 pages of memory. After cancelling the
store and leaving the source scope, weak references to the source instance,
store, decoded module and 16 MiB buffer all cleared. All four stayed
reachable in the baseline. An independently decoded compatible module
read 77 from the surviving array.

The Native check used `kotlin.native.ref.WeakReference` and requested
three collections with `kotlin.native.runtime.GC.collect()`. Replacing
the i32 values with references to a guest function kept all four source
objects reachable on both builds. GC scheduling makes these observations
unsuitable as timing assertions. Automated tests check ownership, identity
and cross-module behavior without requiring reclamation by a deadline.

Choose what to keep across requests according to the host's needs.

| Host keeps | What stays reachable |
| --- | --- |
| A plain struct or array | Its data graph, identity token and immutable type space |
| A bound `instance.exportedFunction(name)` or a guest `funcref` | The defining instance and its store, even when the reference is inside an array |
| A guest-defined table, global or exception tag | Its module for type checks, plus any values in the table or global. A caught exception keeps its tag and arguments |
| An opaque host payload | Whatever the host object refers to |
| A store | Every instance registered with it |

For an export catalog, cache the decoded module and call `module.export(name)`.
Bind a callable only for the lifetime of the plugin, request or UI that uses it.
Release callbacks and handles when that lifetime ends. Compatible instances
can exchange plain data at runtime, but snapshots reject foreign guest objects.
