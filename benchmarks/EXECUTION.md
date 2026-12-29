# Execution measurements

Measured on an Apple M4 Max running macOS arm64. JVM used Corretto
17.0.21.1 and JMH 1.37. Native used Kotlin 2.5.0 release binaries.
Times use **milliseconds per operation** unless labeled otherwise.
Lower times are better.

Use [Kotlin/WASI](#linked-kotlinwasi-guest) to study calls and field reads,
[CoreMark](#slot-dispatch-and-coremark) for integer loops and
[alternating stores](#module-reuse) for cache behavior. The
[register study](REGISTER_STUDY.md) includes compilation, UI host calls
and snapshot recovery. The [Core 3.0 comparison](CORE-3.0.md) repeats the
scalar checks after SIMD, Memory64 and the snapshot changes. The
[AOT loop study](vector-study/LOOPS.md) measures the additional cost of
profiling, whole-loop dispatch and Native pinning on the same hosts.
The [module study](module-study/MODULES.md) compares Kotlin AOT, direct
bytecode, static Native kernels and JIT with the register VM. It includes
guest-only edit costs and restores with cold and reused code caches.

## Scalar registers and SSA

The 2026-12-19 comparison uses `4ebf6f4` as the baseline. Both builds run
the same benchmark code, including the unit-cost fuel case. The
[register VM](../wasm-core/EXECUTION.md#ssa-and-register-execution) now
runs scalar functions, typed loops and guarded paths. The original guest
instructions still determine fuel, stack limits and the PC on exit.
The [factorial experiment](REGISTER_STUDY.md) separates the effect of
accumulators and additional superinstructions from these common changes.

### Revision comparison

On the same guest bytes, C improved warm time on seven of nine workloads
on JVM and eight on Native with individual 95% intervals excluding zero.
The simple layout control made no use of registers. With unit fuel the
old engine ran CoreMark entirely in the interpreter. C used the same
30 register programs with or without fuel.

Each host and guest ran eight pairs. The original revision ran first in
pairs 1, 4, 6 and 7. Each observation used a fresh single-call process
and a separate warm process with five warmups and five measurements of
at least one second each. JVM used `-Xbatch`. All 576 timed processes matched the common
references on results, guest heap counts and snapshot bytes. The paired
estimates retain all observations, including the 37 of 288 warm processes
over 110% of their host, guest and revision median.

The time columns show warm medians. Changes are geometric means of
paired ratios. First call excludes decoding and linking. Setup includes
both and the first call. Warm peak RSS covers the full process.

| Guest | Before ms | C ms | Warm Δ, 95% interval | First call | Setup | Warm peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| JVM coremark | 122.72 | 116.47 | −2.3% [−7.1, +2.8] | +10.4% | +10.0% | −0.5% |
| JVM fuel | 418.42 | 117.71 | −72.0% [−72.6, −71.4] | −12.5% | −10.2% | +23.0% |
| JVM kotlin | 72.979 | 54.189 | −23.0% [−27.9, −17.7] | +2.2% | +0.7% | −4.5% |
| JVM compile | 9.0928 | 7.9331 | −12.8% [−14.4, −11.1] | −2.1% | −1.9% | +3.1% |
| JVM layout | 0.065617 | 0.064284 | −1.3% [−6.9, +4.7] | −32.1% | −2.8% | −4.9% |
| JVM scroll | 0.15076 | 0.11627 | −22.3% [−24.8, −19.6] | −15.3% | −6.2% | +0.4% |
| JVM suspend | 0.11688 | 0.037718 | −67.4% [−68.7, −66.1] | −8.2% | +6.1% | +10.5% |
| JVM state | 0.22903 | 0.063307 | −72.8% [−73.8, −71.7] | −28.7% | −14.8% | +1.3% |
| JVM mixed | 0.78022 | 0.17376 | −79.5% [−81.5, −77.3] | −62.7% | −23.9% | +5.6% |
| Native coremark | 215.48 | 193.04 | −8.3% [−13.8, −2.5] | −8.1% | −7.6% | +1.1% |
| Native fuel | 1285 | 200.72 | −84.1% [−85.1, −83.1] | −84.0% | −83.7% | +2.8% |
| Native kotlin | 183.99 | 122.3 | −33.7% [−37.5, −29.6] | −32.1% | −17.3% | −0.7% |
| Native compile | 24.158 | 18.964 | −20.3% [−24.4, −15.9] | −6.9% | +11.9% | +1.0% |
| Native layout | 0.15856 | 0.16068 | −1.7% [−11.5, +9.1] | +3.4% | +3.0% | +1.1% |
| Native scroll | 0.35904 | 0.25268 | −27.4% [−32.1, −22.4] | +0.5% | +1.4% | +3.4% |
| Native suspend | 0.44245 | 0.18281 | −59.1% [−62.0, −55.9] | +66.0% | +66.2% | +0.7% |
| Native state | 0.79924 | 0.18751 | −76.8% [−77.6, −75.9] | −0.1% | +18.6% | +2.6% |
| Native mixed | 1.8946 | 0.15295 | −91.7% [−92.2, −91.2] | −72.7% | −41.3% | +20.3% |

Cold measurements varied more. In unmetered CoreMark, JVM first call
time rose by 10.4% [+1.4, +20.2]. On Native the 66.0% first call
estimate for `suspend` had a wide interval of −13.8% to +219.8%.
Kotlin/WASI on Native improved by 17.3% [−23.7, −10.3] through the
first call and by 16.0% [−22.7, −8.7] including process startup and exit.

### Equal work across revisions

An independent run repeated the eight pairs with the same number of
calls per interval for both revisions. Divide one second by the geometric
mean of the two warm medians above and round up, separately for each host
and guest. Each warm process made one first call followed by ten intervals.
CPU sums user and system time over that whole process, including warmup
and JIT compilation. The paired warm intervals use only the last five
intervals. All 576 timed processes matched the same references.

| Guest | JVM calls | JVM warm Δ | CPU | Peak RSS | Native calls | Native warm Δ | CPU | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| coremark | 9 | −6.0% [−9.8, −2.1] | −4.0% | −0.6% | 5 | −9.7% [−15.5, −3.6] | −11.2% | +2.3% |
| fuel | 5 | −72.0% [−72.7, −71.3] | −66.5% | +22.3% | 2 | −84.4% [−84.9, −84.0] | −84.4% | +2.7% |
| kotlin | 16 | −25.9% [−27.1, −24.6] | −19.7% | −4.9% | 7 | −32.1% [−33.5, −30.7] | −31.4% | −1.4% |
| compile | 118 | −15.3% [−19.1, −11.3] | −10.0% | −6.4% | 47 | −20.1% [−20.8, −19.4] | −19.2% | −0.8% |
| layout | 15,398 | +1.4% [−1.4, +4.3] | −0.1% | −1.5% | 6,265 | +0.2% [−3.0, +3.5] | +0.4% | +0.8% |
| scroll | 7,554 | −20.8% [−23.5, −18.0] | −16.6% | +3.4% | 3,321 | −25.8% [−29.4, −22.1] | −25.5% | −0.3% |
| suspend | 15,062 | −66.7% [−68.2, −65.1] | −56.1% | +9.5% | 3,517 | −58.7% [−63.2, −53.7] | −60.7% | +0.7% |
| state | 8,305 | −72.3% [−74.4, −69.9] | −58.3% | +7.4% | 2,584 | −76.4% [−77.0, −75.8] | −76.5% | +2.7% |
| mixed | 2,716 | −78.8% [−79.4, −78.1] | −75.8% | −5.0% | 1,858 | −91.4% [−92.2, −90.5] | −91.8% | +17.6% |

With equal work, unmetered JVM CoreMark went from 120.74 to 115.23 ms.
The time-based run had a wider interval including zero. Only the simple
layout control had a warm interval spanning zero on either host in the
fixed-work run. For mixed arithmetic JVM peak RSS went from 99.5 to
94.0 MiB and Native went from 16.8 to 19.6 MiB. JVM CoreMark with fuel
still increased from 109.2 to 133.4 MiB, +22.3% [+20.5, +24.1].

### Host memory

A separate four-pair JVM probe enabled HotSpot Native Memory Tracking
in summary mode and sampled `ThreadMXBean` at interval boundaries.
Values below are median bytes allocated by the calling thread per guest
invocation across four measured intervals and four processes. Each
process used four warmups with the same invocation count.

| Guest | Calls per interval | `4ebf6f4` | C |
| --- | ---: | ---: | ---: |
| CoreMark | 3 | 14,395 | 14,395 |
| CoreMark with fuel | 2 | 14,552 | 14,552 |
| Kotlin/WASI | 6 | 3,939,581 | 3,939,581 |
| Suspend | 15,062 | 19,752 | 22,160 |
| State | 8,305 | 98,200 | 28,328 |
| Mixed | 906 | 694 | 734 |

The short mixed intervals included warmup effects. In all eight processes
the last measured interval reached 664 bytes per call. See the [longer
fixed-work comparison](REGISTER_STUDY.md#equal-work-and-memory) across
the four schedules.

With fuel both builds committed 66 MiB to the Java heap. At exit the
median committed under `Arena Chunk` rose from 2.6 to 30.8 MiB. Without
fuel both builds used registers and this category measured 30.7 and
29.5 MiB. Committed bytes at exit and peak resident bytes measure
different things. Neither measures the live guest heap.

A second control varied HotSpot compilation. Each of the two CoreMark
cases used eight balanced rounds crossing revision with compilation
settings, 64 cold processes in total. Both settings used `-Xbatch` and
Native Memory Tracking. With fuel and normal tiered compilation, median
peak RSS rose from 110.2 to 132.3 MiB, +20.4% [+18.4, +22.4]. With
`-XX:TieredStopAtLevel=1` the same binaries went from 94.9 to 83.8 MiB,
−11.7% [−11.9, −11.6]. This isolates a sensitivity to the compilation
policy. The default profile keeps tiered compilation unrestricted.

On Native a separate four-pair probe per allocator read
`GC.lastGCInfo.memoryUsageAfter["heap"]` after linking, after one call
and after a fixed number of additional calls. It forced collection at
each point and checked another call afterwards to keep the store live.
With default paging the last mixed reading rose from 5 to 5.5 MiB after
18,580 additional calls. Many readings changed in 128 KiB increments.

With [per-object allocation](https://kotlinlang.org/docs/native-memory-manager.html#disable-allocator-paging)
the same mixed reading went from 194,792 to 196,160 bytes. Median changes
were −35,944 bytes for CoreMark, +13,328 with fuel, +38,296 for Kotlin/WASI,
+63,872 for compile and at most +2,200 for each remaining workload.
These are retained host heap measurements under a different allocator.
Use the unmodified binaries above for peak RSS and timing.

### Main regression checks

The 2026-12-20 check kept the benchmark sources and build scripts at
`4ebf6f4` in both builds. Only `:core` changed. It ran the 13 required
workloads from the [main gate](tools/performance_gate.py) plus local
transfer and first invocation. Four pairs per workload and host ran
in baseline-first, C-first, C-first, baseline-first order. Each of the
240 processes used three warmups and five measured 500 ms intervals.
JMH used `-Xbatch -Xmx1g`. Native used the release profile with a GC
after each iteration. This shorter check does not evaluate the external
runtime gate.

| Enabled workload | JVM time change | Native time change |
| --- | ---: | ---: |
| Recursive Fibonacci | +2.2% [−24.7, +38.6] | +1.8% [−2.8, +6.6] |
| Rotate and XOR loop | −22.3% [−27.2, −17.2] | −49.2% [−57.1, −39.7] |
| JSON parser | −1.3% [−3.8, +1.2] | −24.2% [−43.1, +1.1] |
| Local transfer | −96.1% [−96.3, −95.9] | −93.3% [−94.5, −91.7] |
| First invocation | −59.5% [−60.2, −58.7] | −54.3% [−76.4, −11.6] |

No paired interval was entirely above zero. Several were wide enough
to allow substantial slowdowns. The largest positive estimates were
decoding, validating and instantiating 5 MiB on JVM (+13.2% [−23.0,
+66.6]) and a suspending guest-to-host round trip on Native (+20.7%
[−8.7, +59.6]). Encoding and restoring 64 MiB snapshots had intervals
spanning zero on both hosts.

### Work performed

An instrumented JVM replay of the fixed 100-iteration CoreMark guest
counted dispatches separately from the timing runs. The code counts
include table targets, recovery data and escape rows in the admitted
programs. They exclude the shared scratch arrays and Kotlin objects.

| CoreMark | `4ebf6f4` | SSA, A | SSA, C |
| --- | ---: | ---: | ---: |
| Register programs executed | 24 | 30 | 30 |
| Register instructions executed | 33,222,601 | 25,759,005 | 22,313,140 |
| Of those, register moves | 8,265,694 | 2,419,458 | 1,381,858 |
| Encoded 32-bit words | 3,142 | 2,181 | 2,033 |

Adding the accumulator to C kept the dispatch count unchanged. It can
save register accesses between rows. Counting dispatches alone cannot
establish a performance benefit. The mixed loop had no register plan at
`4ebf6f4`. Its new plan executes 69,658 rows in A and 20,503 in C.

The [correctness test](src/commonTest/kotlin/io/heapy/kwasm/benchmarks/CoreMarkExecutionTest.kt)
compares the score and final memory with single stepping. It requires both
register modes to admit programs and the unit-cost run to pay exactly the
same fuel as single stepping.

The [full-module scan](REGISTER_STUDY.md#reproduce) includes functions
and loops that the timed inputs never reach. Cached and on-demand IR gave
the same code, source PCs, operand recovery maps and costs. JVM and Native
matched in all four variants.

| Module | Source positions | SSA graphs | Plans | Wide | Direct call eligible | Words A/B | Words C/D |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| CoreMark | 3,816 | 54 | 54 | 7 | 1 | 2,980 | 2,778 |
| Kotlin/WASI | 296,459 | 469 | 77 | 20 | 74 | 2,264 | 2,222 |
| Compiler and UI | 218,868 | 191 | 56 | 14 | 56 | 1,969 | 1,909 |
| Wasm 3.0 core | 40,642 | 4,283 | 382 | 253 | 214 | 7,475 | 6,683 |
| WASI Preview 1 | 1,536,257 | 7,088 | 5,780 | 1,359 | 93 | 443,026 | 424,019 |

The last two rows use the [pinned suites](../wasm-tck/README.md#pinned-scheduled-conformance-gate).
The scan took all 1,995 valid binary modules from the generated scripts,
including definition-only modules and modules expected to fail during
linking or initialization. It also checked the 72 WASI executables.
Malformed and invalid modules belong to the separate conformance run.

Across 2,096,042 source positions the scan produced 12,085 scalar graphs
before the VM's selection policy. The common passes marked 66,967 of
226,207 rows for removal, including structural rows and redundant copies.
The graphs contained 18,145 join entries. The cached and on-demand SSA
fingerprints matched on both hosts. The scan found 6,349 candidate register
plans and 2,024 candidate inline paths. Enabling numeric globals admitted
514 more plans in WASI and one more in Wasm 3.0 core. Of these 515 plans,
93 write a global. None of the five groups used the five-operation load
tree. Its measured benefit is confined to the mixed arithmetic workload.

### Differential and conformance checks

The [numeric](../wasm-core/test/wasm/core/RegisterDifferentialTest.kt)
and [control-flow](../wasm-core/test/wasm/core/I32ControlDifferentialTest.kt)
generators compare register execution with single stepping. The eight
families cover joins, recursion, integer simplification, mixed arithmetic,
global updates, arithmetic chains and two forms of load chains. The tests
compare results, trap kinds, guest traces, fuel and affected memory and
globals. They reinterpret floating results to expose the raw bits.

For a separate release check, each JVM variant ran all eight families
with seeds 2,162,048 through 2,362,047. Native C ran seeds 2,362,048
through 2,462,047. All 7,200,000 generated cases matched. Routine tests
run smaller fixed ranges on every build.

With stack assertions enabled, A through D and the shared dispatcher
using D each passed 811 tests on JVM and 763 on macOS arm64. C also
passed 750 tests on the arm64 iOS simulator. Each of these eleven runs
included 39,132 pinned Wasm commands and 72 WASI fixtures. All produced
and resumed the same 519-byte
[portable snapshot](../wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/PortableSnapshot.kt).
It holds a live i64 result across a host suspension. The separate
[Kotlin/WASI command](../samples/wasi-cli/src/hostTest/kotlin/CommandTransfer.kt)
also resumed a JVM snapshot on macOS and iOS. The Android host suite
passed 740 tests. Linux x64 and arm64 were compile checks only.

### Host binary footprint

These are bytes on disk for the [register study](REGISTER_STUDY.md).
The JVM columns cover only `:core`. The class column sums uncompressed
`.class` entries. The Native executable also links the measurement
harness and runtime dependencies. The three guest binaries are external.

| Build | Core JAR | JVM class files | macOS arm64 executable |
| --- | ---: | ---: | ---: |
| `4ebf6f4` | 955,172 | 1,956,772 | 4,678,976 |
| A | 1,055,107 | 2,182,793 | 4,789,392 |
| B | 1,057,531 | 2,192,760 | 4,789,456 |
| C | 1,056,667 | 2,187,309 | 4,806,560 |
| D | 1,059,189 | 2,198,885 | 4,806,624 |
| Shared dispatcher | 1,061,217 | 2,201,837 | 4,806,928 |

The [iOS size check](../scripts/verify-ios-core-footprint.sh) measured
887,352 incremental bytes for the arm64 release framework with
`smallBinary` and `latin1Strings`. The same check at `4ebf6f4` measured
805,256 bytes. The increase was 82,096 bytes (10.2%). Both builds were
below the 1,500,000-byte budget. This measures linked runtime size
independently of guest bytecode and the store's cache.

### Arithmetic parity

An independent replay exercised all 136 scalar operators through the
interpreter's numeric stack. Each operator received the Cartesian product
of 31 edge bit patterns and 8,192 further pairs from a fixed seed. Unary
operators used the first argument. Of 1,244,808 cases, 31,313 trapped.
Every trap kind and every result bit matched across the new JVM and
Native builds. The JVM matched `4ebf6f4` byte for byte.

On Native 124 results changed relative to `4ebf6f4`, all in `f32` or
`f64` addition or multiplication with two NaNs. Each difference selected
the other operand's quieted NaN. At least one input in every pair had a
noncanonical payload. [WebAssembly permits this choice](https://www.w3.org/TR/wasm-core/#aux-nans).
The [register tests](../wasm-core/test/wasm/core/RegisterNumericTest.kt)
require a canonical payload for canonical inputs and exact positive
canonical bits with `canonicalizeNaNs` enabled.

## Main suite at `bf94279`

On 2026-12-18 both the main and [external comparison](README.md#coremark-and-external-runtimes)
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
the [field reader](../wasm-core/src/io/heapy/kwasm/ir/InlinePlan.kt) change.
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
