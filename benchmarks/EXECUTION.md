# Execution measurements

Measured 2026-12-18 on an Apple M4 Max running macOS arm64. JVM used Corretto
17.0.21.1 and JMH 1.37. Native used Kotlin 2.5.0 release binaries.
Times use **milliseconds per operation** unless labeled otherwise.
Lower times are better.

Use [Kotlin/WASI](#linked-kotlinwasi-guest) to study calls and field reads,
[CoreMark](#slot-dispatch-and-coremark) for integer loops and
[alternating stores](#module-reuse) for cache behavior. Compiler plugins
and dynamic UI need their own workloads.

## Main suite at `bf94279`

Both the main and [external comparison](README.md#coremark-and-external-runtimes)
runs used three warmups and five one-second measurements per fork. JMH used
five forks. Native used a separate process for each benchmark. The comparison
uses Chasm 2.5.0 pinned at `017ec97`, with identical module bytes and inputs.
CoreMark uses 100 fixed iterations.

Deltas compare wall time with `7614d92` on the same host. Both revisions
already include the shared IR. All 18 rows on each host stayed within
the 10% regression budget. Positive deltas mean longer execution.

| Workload | JVM | JVM Δ | Native | Native Δ |
| --- | ---: | ---: | ---: | ---: |
| Fixed CoreMark | 134.78 | -21.5% | 209.58 | -0.8% |
| fib(35) | 153.68 | -11.3% | 282.09 | -2.9% |
| JSON | 0.00527 | -20.3% | 0.01003 | -11.4% |
| SHA-256 | 0.25835 | -8.0% | 0.49889 | -2.9% |
| Mixed i64/f32/f64 | 0.67063 | -1.1% | 1.80 | -3.5% |
| Local transfer | 0.44997 | +1.2% | 0.58255 | -5.3% |
| Local transfer, checks off | 0.45612 | +2.1% | 0.58486 | -4.6% |
| First invocation | 0.00673 | +1.7% | 0.01770 | +0.3% |
| Decode, validate, instantiate 5 MiB | 0.17019 | -6.3% | 0.63966 | -6.2% |

The largest increases were JVM local transfer with checkpoints compiled
out (+2.1% ± 3.3 pp) and Native snapshot encoding (+1.8% ± 5.0 pp).
Both intervals include zero. With checkpoints enabled, JVM first invocation
rose 1.7% ± 1.2 pp and local transfer rose 1.2% ± 0.6 pp. Use the
[balanced history procedure](README.md#running-and-gating) to check small
changes across interleaved runs.

| Check | JVM | Native |
| --- | ---: | ---: |
| Checkpoint overhead | -0.84% ± 2.04 pp | 0.53% ± 0.74 pp |
| 64 MiB snapshot encode, GiB/s | 42.44 | 13.95 |
| 64 MiB snapshot restore, GiB/s | 41.83 | 15.05 |
| kwasm / Chasm, geometric mean | 0.797× | 0.764× |

Both checkpoint intervals include zero and stay below the 5% budget.
Uncertainty is in percentage points. Snapshot throughput is informational.
The separate comparison against Chasm measured these times.

| Workload | JVM kwasm | JVM Chasm | Native kwasm | Native Chasm |
| --- | ---: | ---: | ---: | ---: |
| CoreMark | 135.21 | 65.10 | 209.74 | 110.62 |
| fib(35) | 152.04 | 320.34 | 274.77 | 618.49 |
| JSON | 0.005197 | 0.007684 | 0.009990 | 0.01387 |
| SHA-256 | 0.25432 | 0.42002 | 0.49212 | 0.87616 |

The four-workload geometric mean favors kwasm on each host. CoreMark still
takes 2.08× as long on JVM and 1.90× on Native. An isolated CoreMark run
after sharing fixture setup with the correctness test (`321d7c1`) measured
134.58 ms on JVM and 209.32 ms on Native.

## Linked Kotlin/WASI guest

The [guest profiler](README.md#workloads) ran the same Kotlin 2.5.0 new-EH
binary with 9,369 functions on both hosts. Its SHA-256 was
`94285a46be195017b77a18f0fb7982e5182ebc8dc6c83e3409389c75c3fcc331`.
Each cell is the median of five successful calls to `startUnitTests`.
The guest exercises the Kotlin standard library, serialization and the host
ABI. Timing uses the host clock and random source. It excludes decoding,
linking, startup and output verification.

| Revision | Host | Fresh | After another store | Immediate repeat |
| --- | --- | ---: | ---: | ---: |
| `39c7694` | JVM | 112.066 | 103.594 | 103.145 |
| `39c7694` | Native | 268.907 | 258.937 | 258.166 |
| `7614d92` | JVM | 81.808 | 77.417 | 75.641 |
| `7614d92` | Native | 186.881 | 179.937 | 181.823 |
| `3865ac6` | JVM | 80.068 | 75.004 | 74.971 |
| `3865ac6` | Native | 181.628 | 176.851 | 176.114 |
| `bf94279` | JVM | 76.046 | 72.296 | 71.607 |
| `bf94279` | Native | 177.167 | 171.275 | 169.885 |

At `bf94279`, the profiled store on each host planned 4,125 bodies.
It cached IR for 4,096 of them, using 287,424 bytes of IR and 9,606 bytes
of fusion metadata. None of the 1,380 candidates for i32 slot code matched.
This guest benefits from the shared dispatcher and its call paths.
Optimizing the i32 tier alone would miss this workload.

### Choosing a specialization

With fixed WASI input both hosts counted 5,346,644 instructions and 500,729
function entries. The most frequent entry was `String.length` with 84,936
calls. Two other string field readers had 37,294 calls each. A guarded field
read at a guest call now skips materializing the callee on a successful match.
This uses the shape of the validated code and works without function names.

This separate comparison uses medians of **seven** calls per cell. It isolates
the [field reader](../wasm-core/src/io/heapy/kwasm/ir/FieldRead.kt) change.
After each profile both hosts ran an untimed check with a fixed clock and
random seed. Within each host the three execution modes agreed on output,
memory, table sizes and WasmGC statistics. The two metered modes consumed
the same fuel.

| Scenario | JVM 06c088f | JVM 8c13534 | Native 06c088f | Native 8c13534 |
| --- | ---: | ---: | ---: | ---: |
| Fresh | 87.516 | 80.938 | 226.160 | 186.744 |
| After another store | 83.462 | 77.513 | 215.728 | 179.951 |
| Immediate repeat | 83.707 | 76.740 | 216.832 | 181.009 |

With a 256 MiB WasmGC quota the guest made 48 boundary checks. Between
`a5198ab` and `d772c2a` full walks fell from 48 to 2 on both hosts.
Node visits fell from 229,849 on JVM and 229,813 on Native to 3,639 each.
The quota still checks incoming references and invalidates its bound on
host writes.

## Slot dispatch and CoreMark

The comparison against the same 18 main workloads at `7614d92` caught a
regression at `9933f2c`. JVM CoreMark rose from 171.66 to 261.26 ms.
It was the only main row outside the 10% budget on either host. Native
CoreMark went from 211.32 to 217.28 ms.

A diagnostic run of the fixed 100-iteration guest counted 33,222,601
slot rows, including 8,265,694 moves and 4,763,974 loads. Just 301 exits
needed the main interpreter. The short JVM runs also exposed sensitivity
to the host heap range. A 512 MiB maximum gave 158 ms, the normal 9 GiB
maximum gave 269 ms and disabling compressed references gave 153 ms.
These are single-fork diagnostics. The generated AArch64 loop for the
default heap repeatedly spilled and reloaded live values around dispatch.
The main comparisons use the original JVM settings.

The loop now receives scratch arrays, memory and checkpoint inputs.
One return word tells the caller how to publish a result or reconstruct
guest frames. A table branch reads the selected target and signed
counter adjustment together. This keeps frames and the store outside
the loop on both hosts. At `3865ac6` JVM CoreMark recovered to 137.57 ms
and Native ran in 212.56 ms. The main table above shows the repeat after
changes to initialization and snapshot ownership.

An untimed replay of CoreMark at `addcb12` checked the expected score and
identical memory contents in all three modes. Single stepping and metered
IR dispatch each charged 79,965,131 instructions on both hosts. The third
run enabled slot plans, with 24 of 56 candidates admitted. Functions 8, 5
and 2 accounted for 86% of source instructions. The profile counts guest
instructions, which need not have equal execution time. The
[CoreMark test](src/commonTest/kotlin/io/heapy/kwasm/benchmarks/CoreMarkExecutionTest.kt)
repeats the score, memory and fuel checks before the gate runs.

At `478eef8`, a JVM replay counted visits to source PCs in the scalar run
and matched their enclosing bodies to the plans selected by a fresh
unmetered run of the same module. Those regions contained 73,990,836
instructions, **92.5%** of all visits. This is an upper bound on execution
inside slot plans because a plan can exit early. Function 8 fit in a
133-row plan. Two loops with calls in function 7 accounted for 2,355,200
visits outside the planned regions. Compare that with the Kotlin/WASI
guest above, where the executed code produced no such plans.

## Lowering the full modules

A separate check at `d16308e` compiled only
[binary and IR](../wasm-core/EXECUTION.md#current-pipeline) with the Kotlin
standard library and kwasm annotations. It visited every function and nested
body in these two modules, including code a benchmark might never execute.

| Module | Functions | Bodies | Instructions | Stack maps | Branch targets checked | Slot plans |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Kotlin/WASI | 9,369 | 38,138 | 258,321 | 296,459 | 7,074 | 2 |
| CoreMark | 15 | 256 | 3,560 | 3,816 | 190 | 41 |

For each body, the check compared cached and on-demand lowering, then
requested a map at every PC, including the end. For reachable branches
with an in-function target it checked the stack prefix, label operands
and remaining control depth. JVM and Native produced matching fingerprints
of the IR, maps and slot code under identical planning options.

The two Kotlin/WASI slot plans covered `kotlin.text.isWhitespaceImpl`
and `kotlin.text.isOtherUppercase`. Neither was admitted during the
timed workload. The static scan also found 1,056 field reader shapes.
Dynamic call counts determined which ones mattered.

## Checkpoint overhead in separate processes

The [balanced profile](README.md#measurement-methodology) runs the same
four pairs on one revision. Each mode gets eight processes per workload,
with three warmups and five one-second measurements per process. JMH uses
`-Xbatch`. The gate combines the approximate 95% half-widths of the process
means. These results describe a different JVM compilation policy from the
main suite above.

The three percentage columns show the enabled time relative to the same
revision with checkpoints compiled out. The last two give ms/op.

| Workload | `a0a6e94` | `478eef8` | `3865ac6` | `3865ac6` off | `3865ac6` on |
| --- | ---: | ---: | ---: | ---: | ---: |
| fib(35) | +9.7% | -4.3% | -4.1% | 156.87 | 150.41 |
| SHA-256 | +7.3% | -1.3% | +2.3% | 0.25485 | 0.26069 |
| JSON | +45.8% | +18.6% | +1.0% | 0.00532 | 0.00538 |
| Host to guest | +1.7% | +0.1% | +1.9% | 0.000289 | 0.000295 |

The geometric mean moved from **14.93% ± 0.57 pp** to **2.90% ± 1.47 pp** and
then to **0.24% ± 0.85 pp**. The first run exceeded the 5% budget.
The two later runs passed. At `3865ac6`, JSON measured +1.02% ± 2.42 pp.
This interval includes zero. SHA-256 measured +2.29% ± 0.92 pp. The
enabled fib(35) path took less time, which can reflect JVM compilation
and code layout as well as dispatch costs.

The executor chooses its loop by the presence of recursive calls.
A load or store reads the active memory and its size together. A fused
argument goes straight to the callee on a successful call. On a pause
the caller exposes the same operands and PC as single stepping.

## Isolating individual changes

Use the [short profiles](README.md#workloads) with `--no-parallel`. Each
score averages five 300 ms measurements after three warmups per fork. JVM
used two forks and Native a process per benchmark. These are individual runs.
Small shifts, particularly JVM differences between forks, need repetition.

### Module reuse

Each operation sums the results of 4,096 distinct small functions. First
execution includes instantiation and store cancellation. Alternating changes
stores on every operation. Both stores share a single decoded module.

| Scenario | JVM ba6db98 | JVM 7614d92 | Native ba6db98 | Native 7614d92 |
| --- | ---: | ---: | ---: | ---: |
| First execution | 12.189 | 0.361 | 29.708 | 1.023 |
| Alternating stores | 10.811 | 0.237 | 29.115 | 0.664 |
| Immediate repeat | 0.412 | 0.240 | 0.631 | 0.643 |

First execution and alternating stores no longer pay for linear scans of
earlier bodies. The immediate repeat on Native was 1.9% slower in this
pair. The comparison spans multiple changes to planning and dispatch.

### Calls and exceptions

The `guestCalls` profile forwards four scalar arguments 4,096 times.
The second revision includes the new frame representation and IR transfers.

| Transfer | JVM d6de331 | JVM 5eea4e4 | Native d6de331 | Native 5eea4e4 |
| --- | ---: | ---: | ---: | ---: |
| Direct | 1.332 | 1.125 | 2.801 | 2.672 |
| Indirect | 1.686 | 1.178 | 3.989 | 2.863 |
| Reference | 1.709 | 1.233 | 3.998 | 2.932 |
| Tail direct | 1.587 | 1.059 | 3.724 | 2.733 |
| Tail indirect | 1.714 | 1.169 | 3.913 | 2.908 |
| Tail reference | 1.703 | 1.171 | 3.955 | 2.970 |

A separate pair isolates skipping redundant result moves on return. The
Native times decreased for all six paths. The JVM tail-indirect row rose,
with JMH reporting ±0.209 ms on the second run. This pair does not resolve
the direction of change for that row.

| Transfer | JVM a24f2ee | JVM cded2b3 | Native a24f2ee | Native cded2b3 |
| --- | ---: | ---: | ---: | ---: |
| Direct | 1.252 | 1.155 | 2.701 | 2.605 |
| Indirect | 1.404 | 1.243 | 2.878 | 2.759 |
| Reference | 1.281 | 1.199 | 3.152 | 2.799 |
| Tail direct | 1.149 | 1.136 | 2.758 | 2.707 |
| Tail indirect | 1.194 | 1.302 | 2.993 | 2.891 |
| Tail reference | 1.217 | 1.207 | 3.013 | 2.899 |

The `guestExceptions` profile handles 1,024 values through `try_table`.
Unwinding guest frames directly reduced throw times on both hosts. The JVM
ordinary-return control got slightly slower in this pair.

| Path | JVM b1f87f9 | JVM ca3a946 | Native b1f87f9 | Native ca3a946 |
| --- | ---: | ---: | ---: | ---: |
| Normal return | 0.206 | 0.214 | 0.474 | 0.439 |
| Local throw | 1.236 | 0.183 | 18.587 | 0.398 |
| Throw in callee | 1.300 | 0.242 | 18.767 | 0.537 |

### Storage and host boundaries

The `resources` profile grows a fresh memory to 32 pages, moves a MiB
inside one memory or makes 32 numeric host calls with a live chain of
4,096 structs. The limited case uses a 256 KiB WasmGC quota.

| Operation | JVM 569a89c | JVM d772c2a | Native 569a89c | Native d772c2a |
| --- | ---: | ---: | ---: | ---: |
| Grow one page at a time | 4.823 | 0.147 | 2.429 | 0.506 |
| Overlapping copy | 0.146 | 0.020 | 0.094 | 0.019 |
| 32 calls, limited | 2.780 | 0.004 | 5.161 | 0.022 |
| 32 calls, unlimited | 0.004 | 0.004 | 0.020 | 0.020 |

Growth can reserve spare capacity. Inspect `store.storageStats()` when
comparing memory use. JVM copy times varied widely on the first revision.
The boundary speedup depends on the host leaving the graph unchanged.

### WasmGC at `bf94279`

The [WasmGC profile](src/commonMain/kotlin/io/heapy/kwasm/benchmarks/WasmGcBenchmark.kt)
times guest invocations or snapshot operations on a prepared instance.
Times here are **microseconds per operation**. Creation and copy use 65,536
elements. The snapshot contains one populated `i32` array of this size and
a pending import. Restore includes creating a store, resuming to the final
element read and cancelling the store.

| Operation | JVM | Native |
| --- | ---: | ---: |
| Allocate i8 array | 0.90 | 2.66 |
| Allocate i32 array | 1.76 | 6.72 |
| Copy i32 array | 4.62 | 4.89 |
| Read 4,096 i32 elements | 251.53 | 760.08 |
| Write 4,096 i32 elements | 245.40 | 710.19 |
| Create 1,024 mixed structs | 142.00 | 404.71 |
| Capture | 36.64 | 80.67 |
| Restore and resume | 29.79 | 73.37 |
| Capture, restore and resume | 67.93 | 151.35 |

Use the [dedicated WasmGC comparison](WASM_GC.md) to isolate the change
in array and struct representation.
