# kwasm performance compared with other WebAssembly engines

Measured on December 21, 2026 at [kwasm `7317357`](https://github.com/Heapy/kwasm/tree/7317357da671e5def82add69cb356fd240855b69).
The host was a 14-core Apple M4 Max with 36 GiB of RAM running macOS 27.2.1
on arm64. The Kotlin builds used Kotlin 2.5.0 and the JVM runs used
Amazon Corretto 17.0.21.1.

**kwasm beat [Chasm 2.5.0](https://github.com/CharlieTap/chasm/releases/tag/2.5.0)
on three of four workloads** on both the JVM and Kotlin/Native. The geometric
mean speedup was **1.34× on the JVM and 1.75× on Native**. CoreMark was the
exception. kwasm took 1.97× as long as Chasm on the JVM and 1.66× as long
on Native.

## Warm execution

Each time is the median of four process means for one guest invocation.
Lower times are better. The last column gives the geometric mean of
`kwasm JVM time / engine time`, with equal weight for each workload.
A speed of 2× means the engine took half as long as kwasm JVM.
The measurements exclude setup and initial compilation.

### Interpreters

| Engine | CoreMark (ms) | fib(35) (ms) | JSON scan (µs) | Bitwise loop (µs) | Speed vs. kwasm JVM |
|---|---:|---:|---:|---:|---:|
| kwasm JVM | 132.1 | 146.6 | 5.42 | 238.5 | 1.00× |
| Chasm JVM | 67.08 | 331.3 | 7.69 | 465.4 | 0.75× |
| kwasm Native | 194.4 | 269.5 | 7.09 | 292.6 | 0.69× |
| Chasm Native | 116.8 | 638.1 | 14.63 | 934.0 | 0.40× |
| wasm3 (C) | 20.96 | 233.0 | 1.92 | 133.2 | 2.12× |
| Chicory (JVM) | 739.0 | 4529.2 | 80.54 | 4286.4 | 0.068× |
| wazero (Go) | 330.1 | 1834.1 | 50.53 | 3228.5 | 0.13× |

kwasm JVM was the fastest interpreter on recursive Fibonacci. wasm3 led
on the other three workloads. Across all four, kwasm JVM was 14.66× as
fast as the Chicory interpreter.

### Compiled execution

| Engine | CoreMark (ms) | fib(35) (ms) | JSON scan (µs) | Bitwise loop (µs) | Speed vs. kwasm JVM |
|---|---:|---:|---:|---:|---:|
| Chicory (JVM bytecode) | 11.10 | 16.76 | 0.686 | 37.74 | 8.49× |
| Wasmtime 52 (Cranelift) | 2.66 | 33.17 | 0.321 | 25.21 | 13.69× |
| V8 (Node.js 24) | 2.82 | 24.27 | 0.251 | 27.14 | 15.22× |
| wazero (ARM64) | 5.09 | 57.86 | 0.292 | 33.27 | 9.68× |
| Wasmtime 45 (Cranelift) | 2.73 | 33.74 | 0.310 | 28.19 | 13.28× |

With JVM bytecode generation enabled, Chicory ran 8.49× as fast as
kwasm JVM across the four workloads. On CoreMark alone, kwasm Native
took 73.1× as long as Wasmtime 52.

CoreMark process means ranged from 2.55 to 4.40 ms for Wasmtime 52,
2.63 to 3.01 ms for V8 and 20.84 to 30.48 ms for wasm3. The Wasmtime
and V8 ranges overlap. Repeat the comparison on a dedicated host before
drawing conclusions from small differences.

## kwasm vs. Chasm on the same platform

The speedup columns divide Chasm's median time by kwasm's median time.
The last two columns estimate the change in kwasm execution time from
paired runs. Negative percentages mean kwasm took less time. These two
calculations use different summaries of the same observations.

| Workload | JVM speedup | Native speedup | JVM time change (95% CI) | Native time change (95% CI) |
|---|---:|---:|---:|---:|
| CoreMark | 0.51× | 0.60× | +95.6% [+92.2%, +99.1%] | +67.8% [+65.3%, +70.3%] |
| fib(35) | 2.26× | 2.37× | -56.0% [-58.0%, -54.0%] | -57.7% [-58.7%, -56.7%] |
| JSON scan | 1.42× | 2.06× | -30.0% [-36.7%, -22.5%] | -51.5% [-52.2%, -50.9%] |
| Bitwise loop | 1.95× | 3.19× | -50.0% [-53.0%, -46.8%] | -68.8% [-69.1%, -68.5%] |
| Geometric mean | 1.34× | 1.75× | -25.9% [-29.2%, -22.5%] | -42.8% [-43.4%, -42.1%] |

The ranges of process means for kwasm and Chasm were disjoint in all
eight workload and platform comparisons.

The approximate 95% confidence intervals use paired log time ratios from
four blocks, a Student's t-distribution with three degrees of freedom
and a transformation back to percentages. For the aggregate row, the
calculation first averages the four log ratios within each block.
The intervals describe repeatability on this machine. Each interval
covers one comparison, with no adjustment for multiple comparisons.

## Cold CoreMark runs

Each row reports medians from eight fresh processes. Each process loaded
one module and made one checked call. Setup started with the module bytes
in memory and included decoding, import binding, instantiation and setting
the iteration count to 100. Total process time also included startup,
file I/O and exit. Each column has its own median.

| Engine | Setup (ms) | First call (ms) | Total process time (ms) | Peak RSS (MiB) |
|---|---:|---:|---:|---:|
| kwasm JVM | 60.21 | 288.1 | 417.9 | 142.5 |
| Chasm JVM | 131.6 | 87.65 | 277.4 | 110.6 |
| kwasm Native | 0.784 | 196.2 | 201.8 | 11.00 |
| Chasm Native | 0.928 | 115.7 | 121.2 | 10.32 |

kwasm finished setup sooner on both platforms. Chasm completed the first
call and the full process sooner and used less peak resident memory.

One preliminary run per configuration warmed the OS file cache. Each
platform used a shared host executable for the two engines. In the eight
measured pairs, the engine running first followed the sequence
`ABBA BAAB` (A = kwasm, B = Chasm). The JVM used `-Xmx1g` with normal
background compilation. The host timed each process from `posix_spawn`
through `wait4`. Peak RSS comes from macOS `ru_maxrss` and covers the
entire process, including the host runtime, libraries and guest.

## Standard project benchmark

A separate run of the project's [`externalComparison` profile](benchmarks/README.md#coremark-and-external-runtimes)
used three warmups and five measurements of one second each. JMH used
five JVM forks. Kotlin/Native used one process per benchmark. This
profile uses means and reports the geometric mean time ratio for the
NFR-1 gate. The median tables above exclude these runs.

| Target | kwasm / Chasm time | kwasm / Chasm speed | CoreMark (ms), kwasm / Chasm | NFR-1 |
|---|---:|---:|---:|---|
| `jvm` | 0.6753 | 1.48× | 140.8 / 81.28 | Pass |
| `macosArm64` | 0.5711 | 1.75× | 195.6 / 121.6 | Pass |

The five Chasm JVM forks averaged 70.9, 71.0, 67.6, 127.8 and 69.1 ms
on CoreMark. The slowest fork raised the mean. All observations were
retained. The main comparison uses medians and varies engine order to
reduce sensitivity to individual runs.

## Workloads and measurement limits

All engines ran the same four Wasm binaries with the same arguments.
The [guest fixtures](benchmarks/src/commonMain/kotlin/io/heapy/kwasm/benchmarks/BenchmarkFixtures.kt)
and [CoreMark configuration](benchmarks/src/commonMain/kotlin/io/heapy/kwasm/benchmarks/CoreMarkFixture.kt)
define the work.

- **CoreMark** ran 100 fixed iterations. The guest clock advanced by
  10,000 ms per read, giving an expected result of 10. The table reports
  elapsed time on the host's monotonic clock for that fixed workload.
  It does not report an official CoreMark score.
- **fib(35)** computed Fibonacci recursively and returned 9,227,465.
- **JSON scan** checked the structure of a 253-byte document and computed
  a checksum. The workload excludes full JSON parsing.
- **Bitwise loop** ran 16,384 rounds of rotations, XOR and addition drawn
  from SHA-256. It does not compute a complete digest.

Warm timings include the host-to-guest call. kwasm used `runBlocking`
with checkpoints enabled and fuel metering disabled. Short calls such
as the JSON scan are especially sensitive to API and export lookup costs.

The JVM runs used one JMH 1.37 thread with `-Xbatch -Xmx1g`. Kotlin/Native
used release binaries with GC after each iteration. Each engine and
workload combination ran in four separate processes, each with three
warmups and five measurements targeting 500 ms per iteration. The four
JVM configurations occupied each position once per workload. Native
runs alternated which engine went first across pairs.

The other engines ran sequentially in four processes per configuration.
Each process ran all four workloads on separate instances. After calibration,
each workload had three warmups and five measurements targeting about one
second per measurement. The C, Go and JavaScript harnesses have different
call overheads, which limits comparisons of very short operations.

The workstation ran without CPU affinity. These four scalar workloads
do not establish performance for Kotlin/Wasm applications, WasmGC, WASI
components, UI workloads or snapshot recovery.

## What to investigate next

The [CoreMark profiles](benchmarks/COREMARK-PROFILE.md) identify two
loops where a direct call limits register execution. Test a side exit
for the sort suffix and register calls across functions on the original guest.
Use wasm3 as a second interpreter reference. On the JVM, the gap between
Chicory's two execution modes makes a bytecode backend for kwasm's shared
SSA IR worth testing. Its speedup would need to be measured on kwasm.

## Engine versions and evidence

- The [project pins](benchmarks/upstreams.lock.json) specify Chasm 2.5.0,
  [Chicory `e2e2e40`](https://github.com/dylibso/chicory/commit/e2e2e4058f49fbffeffc5ea92c54b41534cb45d3)
  and Wasmtime 45.0.0. The [Chicory compiler](https://chicory.dev/docs/usage/runtime-compiler/)
  ran with interpreter fallback disabled.
- [Wasmtime 52.0.0](https://github.com/bytecodealliance/wasmtime/releases/tag/v52.0.0)
  and 45.0.0 used the same [C API harness](benchmarks/tools/wasmtime_reference_runner.c)
  with [Cranelift](https://docs.wasmtime.dev/api/wasmtime/enum.Strategy.html)
  set to `speed`. Only the version and revision constants changed for 52.
- [wasm3 0.9.1-beta.1](https://github.com/wasm3/wasm3/commit/ac3c1dd1386e83be7de548211efd02805eb1dcee)
  was built with Apple Clang and `-O3 -DNDEBUG`.
  [wazero 1.12.0](https://pkg.go.dev/github.com/tetratelabs/wazero@v1.12.0#NewRuntimeConfigCompiler)
  was built with Go 1.27.3. [V8](https://v8.dev/docs/wasm-compilation-pipeline)
  13.6.233.17-node.53 ran under Node.js 24.21.0 with default settings.

The local archive `build/engine-7317357/kwasm-7317357-measurements.zip`
is a separate build artifact. It contains
warm times in milliseconds (`evidence/times.csv`), cold runs and peak RSS
(`evidence/cold.csv`), individual JVM and Native trials (`evidence/trials.json`),
and the medians and paired intervals (`evidence/summary.json`).
After extraction, run `python3 verify.py` from the archive root to check
the results against the raw measurements using only the Python standard
library. The measurement programs are in `drivers/`. The archive excludes
third-party engine sources and binaries.
