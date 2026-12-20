# Portable register VM study

[Reproduce](#reproduce) · [Measured effects](#results-on-apple-silicon) ·
[Dispatch counts](#dynamic-instruction-counts) · [Kotlin 2.5.0 value classes](#kotlin-250-value-classes)

The [scalar SSA pipeline](../wasm-core/EXECUTION.md#ssa-and-register-execution)
and baseline fusions are identical in all builds. Only the register
[instruction selection](../wasm-core/src/io/heapy/kwasm/ir/RegisterChains.kt)
and the corresponding VM handlers vary. A is the baseline **after** the
common changes. The [revision comparison](EXECUTION.md#scalar-registers-and-ssa)
measures the overall effect against the original runtime.

| `-Pkwasm.registerVariant` | Accumulator | Extra superinstructions |
| --- | --- | --- |
| A | off | off |
| B | on | off |
| **C (default)** | off | on |
| D | on | on |

The baseline already combines producers, operations, assignments, some
branches and rotations. C and D compose adjacent SSA uses into arithmetic
pairs, wide triples, dependent loads and loads with pure consumers. A load
and arithmetic on two independent branches of an expression can share
a row. C and D also combine a local copy with a conditional backedge. B and D pass eligible
intermediate results through a single local accumulator. In D the fused
instructions take priority, so C and D must select exactly the same number
of them. A triple can consume all the eligible edges in a short chain.

## Reproduce

Use the repository root on Apple Silicon or Linux arm64/x64, with a JDK
and Python 3.10 or later. Give `build` and `measure` fresh output paths. The build
stages separate JVM classpaths and release Native executables, plus one
copy of each external guest. Use `--offline` for cached Gradle dependencies
and `--kotlin-guest PATH` to reuse an already linked bindgen test module.

```sh
python3 benchmarks/tools/register_study.py build build/register-binaries
python3 benchmarks/tools/register_study.py measure build/register-binaries build/register-results
python3 benchmarks/tools/register_study.py report build/register-results
python3 benchmarks/tools/register_study.py report build/register-results --view variation --verify-logs
python3 benchmarks/tools/register_study.py report build/register-results --view effects
python3 benchmarks/tools/register_study.py report build/register-results --view selection
python3 benchmarks/tools/register_study.py report build/register-results --metric coldNs
python3 benchmarks/tools/register_study.py report build/register-results --metric setupNs
python3 benchmarks/tools/register_study.py report build/register-results --metric processNs
python3 benchmarks/tools/register_study.py report build/register-results --metric coldRssBytes
python3 benchmarks/tools/register_study.py report build/register-results --metric rssBytes
```

Select the measuring JDK with `measure --java /path/to/bin/java`. Use
`--blocks 1 --warmups 2 --samples 3 --ms 300 --cases mixed coremark`
for a smoke run. To compare peak memory for identical work, replace the
duration with a fixed invocation count, e.g. `--cases mixed --operations 4000`.
This applies to each warmup and measurement interval. Keep other builds
and measurements off the machine.
Run `python3 -m unittest discover -s benchmarks/tools -p test_register_study.py`
to check the design and analysis.

For equal work across several workloads use `--operations-from`. The driver
verifies a completed run and divides one second by C's median time per
call for each host and guest, rounding up. All four variants use that
count in every interval. The driver checks the guest and reference result
against the calibration run before timing. The new `settings.json` records
the counts and the SHA-256 of the calibration log.

```sh
python3 benchmarks/tools/register_study.py measure build/register-binaries build/register-equal --operations-from build/register-results
python3 benchmarks/tools/register_study.py report build/register-equal --metric rssBytes --verify-logs --match-selection build/register-results
```

To isolate instruction selection, repeat with **one dispatcher per host**.
Only the `shared` benchmark build reads `KWASM_REGISTER_SELECTION`.
The driver sets it separately for each child process. The planner uses
that schedule with D's handlers. The last command requires matching
guest results, heap counts, snapshot bytes and static cache counters
for each variant across the two studies.

```sh
python3 benchmarks/tools/register_study.py build build/register-shared --shared-dispatch --kotlin-guest build/register-binaries/kotlin.wasm
python3 benchmarks/tools/register_study.py measure build/register-shared build/register-control
python3 benchmarks/tools/register_study.py report build/register-control --match-selection build/register-results --verify-logs
```

For an independent [scan](tools/ir-check/Check.kt), install the Kotlin 2.5.0
command-line compilers for JVM and Native. Set `KOTLINC_NATIVE` or `JAVA` to
override the defaults. Run this outside the measurement window.

```sh
bash benchmarks/tools/ir-check/run.sh build/register-binaries/{coremark,kotlin,guest}.wasm
```

The scan compiles the binary reader and IR without the runtime. It compares
on-demand and cached lowering for each function and nested loop. Before
register selection, it checks SSA definition order, branch entries, source
costs and a graph fingerprint, including graphs too short for the VM.
It validates recovery maps in all four modes and visits every source PC,
including body ends. It checks that accumulator selection preserves source sites
and that all four builds select identical global bindings. It counts load
trees, inlining candidates and global readers and writers, including cold functions.
The script compares the resulting counts and fingerprints across
hosts. Pass additional Wasm files as separate arguments. The scan accepts
the full range of `memory64` and `table64` declarations without allocating
guest memory or tables.

## Workloads

Each process decodes one module and links a fresh store. The [runner](src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/RegisterStudy.kt)
checks each timed result against its first invocation. Before the timed
runs, both hosts execute every requested case with register execution
disabled by a unit instruction cost callback or a listener. The driver
checks the module hash, result, guest heap accounting and serialized
snapshot bytes against those references.

| Case | One operation |
| --- | --- |
| `coremark` | Run the [fixed guest](README.md#coremark-and-external-runtimes) for 100 iterations and check the score. |
| `fuel` | Repeat CoreMark with unit-cost fuel. |
| `kotlin` | Run the linked bindgen Kotlin/WASI test suite and check its console output. |
| `compile` | Run kwasm's WAT composer, binary decoder, validator, scalar SSA, encoder and stack-map checker inside Kotlin/Wasm. Hash the resulting program. |
| `layout` | Place 119 visible grid cells through a host import. Control for the cost of crossing the host boundary. |
| `scroll` | Place the same grid after interpolating and snapping 476 rectangle edges. |
| `suspend` | Run 2,048 iterations, suspend at fuel 10,003, capture, restore into another store and resume both copies with exactly the remaining fuel. |
| `state` | Pause the 2,048-iteration loop just before a mutable i64 global is written, at fuel 10,006. Check both the old global and the new live operand, restore and finish both copies. |
| `mixed` | Execute the existing mixed i64, f32 and f64 loop and check its checksum. |

The [compiler and layout guest](guest/src/wasmWasiMain/kotlin/Workloads.kt)
uses real Kotlin/Wasm code. Compilation covers a small branch-and-loop
module. UI measurements cover layout and host calls without a window or
renderer. Extrapolation to the Kotlin/Native compiler or an entire desktop
application requires measurements of those programs.

## Measurements

The [driver](tools/register_study.py) verifies the staged files against
`files.json` before and after each series. It saves host details and the profile in
`settings.json`, individual process logs, one row per cold/warm pair in
`runs.jsonl` and the analysis in `summary.json`. Both analysis and reporting
require the complete process order recorded in the settings.
Use `--verify-logs` to recheck the reference, cold and warm logs, including
the operation count in each fixed-work sample. The parent records process
time and peak RSS directly in `runs.jsonl`.

- Each block runs four rounds in the orders ABDC, BCAD, CDBA and DACB.
  Each variant occupies each position once and follows every other
  variant once. Hosts alternate first position by round. All runs are
  serial. Each cell starts two fresh processes per round. Both must return
  the same first result and populate identical caches. JVM uses
  `-Xms64m -Xmx512m -Xbatch`.
- `decodeNs` covers decoding and validation. `linkNs` covers store creation,
  instantiation, binding and initialization. `coldNs` is the first call.
  `setupNs` sums those phases, excluding process launch and file I/O.
  `processNs` measures wall time from spawning this single-invocation
  process through exit, including input, reporting and shutdown.
- `warmNs` is the mean of elapsed time divided by invocations in each
  measured interval. Defaults are five warmup intervals, five measured
  intervals of at least one second each and twelve rounds per cell.
- `coldRssBytes` and `rssBytes` are peak RSS from `wait4` for the
  single-invocation and the warmed process respectively, including the
  host runtime. `live` and `allocated` describe WasmGC after the first call.
  `ir`, `fusion`, `code`, `sites` and `scratch` are primitive payload bytes
  at that point. `code` includes operand maps, branch tables and global bindings. `sites`
  counts the packed source positions, excluding scope references.
  `acc` and `fused` count static selections in admitted programs. The
  `selection` view checks that these counts and sizes match on both hosts.
- For diagnosing noise, new logs record the one-minute system load
  before launch (`load1` and `warmLoad1`) and whole-process user plus
  system CPU time (`processCpuNs` and `warmProcessCpuNs`). Compare these
  with `processNs` and `warmProcessNs`. CPU time includes all runtime
  threads and can exceed elapsed time. The `variation` view shows per-block
  medians for load and CPU/wall, plus the range of the selected metric
  relative to each host, guest and variant's median over the full series.
  It flags values over 110% of that median and retains every run.
- Reports show per-cell medians. Changes use the geometric mean of
  within-round ratios with approximate 95% Student intervals on log ratios.
  Negative changes mean lower cost. The unit of replication is a fresh
  process. Intervals describe individual comparisons on one machine.
  They do not correct for multiple comparisons or drift between rounds.

For each metric the two main effects in `summary.json` are the geometric
means of B/A and D/C for the accumulator, and of C/A and D/B for superinstructions.
The interaction is (D/C)/(B/A). An interaction above 1 means the
accumulator costs more, or saves less, with the expanded instruction set.
The `effects` view also reports D/C and D/B directly.

## Results on Apple Silicon

C is the default. Compared with A it reduced warmed CoreMark time,
mixed arithmetic time and time to recover a stateful guest on both hosts.
On JVM it increased the cost of a simpler suspension by 4.0% and Kotlin/WASI
by 2.2%. Adding the accumulator to C increased CoreMark time on both hosts.
Keep B and D available for experiments.

The 2026-12-19 run used an Apple M4 Max, macOS 27.2.1, Corretto
17.0.21.1 and Kotlin/Native 2.5.0 release. Three balanced blocks with the
default time profile ran 1,728 measured processes and 18 reference
processes. All results, guest heap counts and the 364-byte and 372-byte
snapshots matched the references.

### Steady state

| Guest | A ms | B/A | C/A, 95% interval | D/A | D/C, 95% interval |
| --- | ---: | ---: | ---: | ---: | ---: |
| JVM coremark | 119.4 | +3.5% | −5.8% [−6.7, −5.0] | −2.3% | +3.8% [+3.1, +4.5] |
| JVM fuel | 113.53 | +3.4% | +1.3% [+1.0, +1.6] | +1.6% | +0.3% [+0.0, +0.7] |
| JVM kotlin | 49.731 | +1.7% | +2.2% [+0.2, +4.3] | +1.8% | −0.5% [−2.3, +1.4] |
| JVM compile | 7.4361 | −0.9% | −0.4% [−1.5, +0.7] | +0.7% | +1.1% [−0.8, +3.1] |
| JVM layout | 0.062686 | −0.5% | −0.1% [−0.6, +0.3] | −0.2% | 0.0% [−0.6, +0.5] |
| JVM scroll | 0.1124 | +1.2% | +0.6% [+0.0, +1.2] | +0.6% | 0.0% [−0.7, +0.7] |
| JVM suspend | 0.033735 | +8.7% | +4.0% [+3.5, +4.5] | +2.1% | −1.9% [−2.9, −0.8] |
| JVM state | 0.07232 | −0.9% | −13.8% [−15.7, −11.9] | −12.7% | +1.3% [−1.4, +4.1] |
| JVM mixed | 0.28249 | −17.9% | −45.4% [−45.8, −45.0] | −45.9% | −0.9% [−9.9, +9.0] |
| Native coremark | 191.22 | +0.2% | −2.2% [−2.9, −1.6] | −1.5% | +0.8% [+0.1, +1.4] |
| Native fuel | 195.28 | +0.5% | −1.1% [−1.3, −0.9] | −0.8% | +0.3% [−0.3, +0.9] |
| Native kotlin | 116.82 | −0.2% | −0.3% [−1.9, +1.4] | 0.0% | +0.2% [−0.6, +1.1] |
| Native compile | 17.854 | 0.0% | +0.6% [−0.0, +1.3] | +0.2% | −0.4% [−1.1, +0.2] |
| Native layout | 0.15649 | −0.3% | −0.8% [−1.7, +0.1] | −0.5% | +0.3% [−0.4, +0.9] |
| Native scroll | 0.23892 | −0.1% | +0.2% [−0.8, +1.1] | −0.4% | −0.5% [−1.4, +0.3] |
| Native suspend | 0.1661 | −0.4% | −2.0% [−3.3, −0.7] | −1.0% | +1.0% [+0.3, +1.7] |
| Native state | 0.18035 | +2.3% | −3.5% [−4.5, −2.5] | −2.5% | +1.1% [+0.5, +1.6] |
| Native mixed | 0.22974 | +5.1% | −34.7% [−35.9, −33.4] | −32.0% | +4.1% [+3.7, +4.5] |

B reduced JVM mixed arithmetic time by 17.9% but increased it by 5.1%
on Native. In C and D the superinstructions consumed every eligible edge
in this loop, leaving no accumulator traffic. Even so, D took 4.1% longer
than C on Native. Separate binaries can differ in code layout and
optimization as well as instruction selection.

One JVM process in D averaged 241 µs per mixed call across five samples.
The other eleven averaged 145–149 µs each. Keeping every run gives a
D/C interval of −9.9% to +9.0% and an interaction of +20.8% [+10.3, +32.3].
A difference between D and C here cannot be attributed to forwarding.

### Startup and peak memory

Each cell gives the median for C and its paired change from A.
On JVM the cost through the first call increased 1.6% [+0.6, +2.6] on
CoreMark and decreased 1.8% [−3.1, −0.4] on compilation. The first scroll
call took 8.9% longer [+1.5, +16.8]. Including decoding and linking reduced
the estimate to +1.4% [−0.4, +3.3].

Short Native measurements were noisy. In particular, the mixed guest
took 0.31–11.71 ms through the first call in C. The interval for the
+40.9% estimate was −29.8% to +182.8%. Its first call alone was 24.0%
faster [−32.6, −14.2].

| Guest | First call ms | Through first call ms | Process ms | Cold MiB | Warm MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| JVM coremark | 788.4 (+1.3%) | 951.6 (+1.6%) | 1104 (+1.7%) | 120.2 (+0.7%) | 124.8 (−0.5%) |
| JVM fuel | 795.9 (−1.5%) | 942.4 (−1.1%) | 1081 (−1.0%) | 125.2 (+1.0%) | 127.2 (−0.3%) |
| JVM kotlin | 1110 (−1.2%) | 3120 (−0.6%) | 3282 (−0.7%) | 152 (−2.7%) | 165.6 (+0.1%) |
| JVM compile | 1215 (−1.9%) | 3041 (−1.8%) | 3197 (−1.9%) | 163.3 (0.0%) | 173.9 (+0.5%) |
| JVM layout | 9.24 (+2.4%) | 1847 (−0.2%) | 2017 (+0.1%) | 124.8 (−0.8%) | 195.6 (−1.4%) |
| JVM scroll | 21.94 (+8.9%) | 1880 (+1.4%) | 2044 (+1.8%) | 126.8 (+0.9%) | 179.4 (−0.1%) |
| JVM suspend | 45.19 (+3.2%) | 139.7 (+2.5%) | 342 (+2.5%) | 82.57 (+0.3%) | 237.3 (−0.4%) |
| JVM state | 41.06 (−2.3%) | 137.4 (−2.7%) | 323.9 (−0.6%) | 83.09 (+0.2%) | 228.6 (+0.6%) |
| JVM mixed | 22.34 (−20.2%) | 113.6 (−4.6%) | 275.1 (−1.9%) | 76.54 (0.0%) | 104.4 (+12.3%) |
| Native coremark | 187.5 (−1.2%) | 188.5 (−1.2%) | 197 (−0.7%) | 11.22 (−0.1%) | 19.28 (+0.1%) |
| Native fuel | 193.6 (−1.9%) | 195.8 (−1.8%) | 204.8 (−1.5%) | 11.25 (+0.1%) | 19.19 (+0.2%) |
| Native kotlin | 123.6 (+0.8%) | 237.8 (+1.1%) | 256 (+1.0%) | 107.4 (0.0%) | 114.7 (−0.1%) |
| Native compile | 34.86 (0.0%) | 105.2 (−0.3%) | 120 (−1.0%) | 71.86 (−0.1%) | 71.86 (−0.1%) |
| Native layout | 0.1898 (−7.3%) | 70.32 (+0.9%) | 85.2 (+0.9%) | 71.12 (0.0%) | 73.16 (−0.1%) |
| Native scroll | 0.3213 (−1.7%) | 70.35 (−1.1%) | 84.41 (−3.3%) | 71.17 (0.0%) | 72.58 (0.0%) |
| Native suspend | 1.341 (+31.8%) | 1.967 (+6.8%) | 9.437 (+2.1%) | 9.445 (−0.5%) | 20.52 (−0.1%) |
| Native state | 1.05 (−13.0%) | 2.619 (−28.2%) | 12.1 (−8.8%) | 9.438 (−0.5%) | 20.53 (−0.1%) |
| Native mixed | 0.2298 (−24.0%) | 0.4918 (+40.9%) | 10.95 (+28.9%) | 9.656 (−0.6%) | 19.55 (−0.2%) |

### Equal work and memory

The warmed JVM process for `mixed` peaked at 92.8 MiB in A and 104.4 MiB
in C, a paired increase of 12.3% [+11.7, +12.9]. In the five measured
seconds A completed a median of about 17,703 invocations and C completed
32,261. These runs differ in allocation volume even at constant cost per
call.

An independent run used `--blocks 2 --cases mixed --operations 4000`.
The driver verified the same guest, core JARs and Native executables.
Each process ran five warmups and five measured intervals for 40,000
calls after the first invocation. With equal work the RSS difference on
the JVM was much smaller and its interval included zero.

| Host | A peak MiB | C peak MiB | Paired peak Δ | Paired warm time Δ |
| --- | ---: | ---: | ---: | ---: |
| JVM | 94.70 | 94.86 | +0.6% [−0.5, +1.6] | −43.5% [−47.6, −39.0] |
| Native | 19.61 | 19.56 | −0.2% [−0.3, −0.1] | −32.7% [−37.8, −27.2] |

A separate JVM run measured 664 bytes allocated on the calling thread
per invocation in **each** variant. It used the `ThreadMXBean` method
[below](#runtime-prototypes), four balanced process orders and intervals
of 4,000 calls. This measurement excludes allocations on other JVM
threads and the effect of collection timing on RSS.

### Register selection

Code, sites and scratch are bytes. Both hosts gave identical counts.
The accumulator saved a few scratch words in three guests. Only the
expanded schedule reduced the number of encoded rows.

| Guest | Plans | Code A/B → C/D | Sites A/B → C/D | Scratch A/B/C/D | Acc B/D | Fused C,D |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| coremark, fuel | 30 | 8724 → 8132 | 5416 → 5024 | 168/168/160/160 | 40/11 | 49 |
| kotlin | 28 | 2752 → 2704 | 1816 → 1784 | 64/56/64/56 | 5/1 | 4 |
| compile | 26 | 3224 → 3176 | 2136 → 2104 | 64/56/64/56 | 5/1 | 4 |
| layout | 0 | 0 → 0 | 0 → 0 | 0/0/0/0 | 0/0 | 0 |
| scroll | 1 | 168 → 120 | 112 → 80 | 44/44/44/44 | 6/2 | 4 |
| suspend | 2 | 164 → 116 | 104 → 72 | 12/8/12/8 | 6/2 | 4 |
| state | 2 | 244 → 196 | 152 → 120 | 56/56/56/56 | 4/0 | 2 |
| mixed | 1 | 528 → 348 | 336 → 216 | 112/112/112/112 | 9/0 | 5 |

### Dynamic instruction counts

A separate JVM replay counted the second invocation in each process.
Both calls ran the same checks as the timed runner. Counters covered
the entire invocation, including both continuations in each suspension
case. They excluded initialization and the first call. The replay used
the shared dispatcher. For every guest both pairs A/B and C/D executed
identical numbers of register rows. Inline and direct call counts matched
across all schedules.

| Guest | Rows A/B | Rows C/D | Fused C/D | Acc B | Acc D | Inline calls | Direct register calls |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| coremark, fuel | 25,759,005 | 22,313,140 | 3,445,865 | 1,486,712 | 244,448 | 0 | 29,204 |
| kotlin | 280,389 | 274,205 | 6,184 | 6,480 | 296 | 226,593 | 69,006 |
| compile | 28,184 | 27,940 | 244 | 295 | 51 | 8,462 | 5,649 |
| layout | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| scroll | 6,188 | 4,284 | 1,904 | 2,856 | 952 | 0 | 476 |
| suspend | 17,142 | 10,286 | 6,856 | 10,284 | 3,428 | 0 | 0 |
| state | 19,573 | 13,051 | 3,261 | 6,522 | 0 | 0 | 0 |
| mixed | 69,658 | 20,503 | 12,290 | 24,579 | 0 | 0 | 0 |

Each dispatch counts once, including a row that returns to the
interpreter. The fused column counts executions of the seven extra
opcodes. Each accumulator write counts one transfer. For CoreMark,
only 1.1% of D's dispatches wrote the accumulator. Kotlin/WASI and the
compiler made frequent use of the shared short-call paths. On Kotlin/WASI,
the expanded schedule saved just 6,184 register dispatches per invocation.

### Shared dispatcher control

The second series used one JVM classpath and one Native executable.
Only instruction selection varied by process. The workload order, twelve
rounds and interval settings matched the primary series. The
`--match-selection` check confirmed identical guest hashes, results,
snapshot bytes, heap counts and per-variant cache counters in both series.
The table reports warmed time.

| Guest | JVM C/A | JVM D/C | Native C/A | Native D/C |
| --- | ---: | ---: | ---: | ---: |
| coremark | −6.8% [−10.1, −3.3] | +5.3% [+2.9, +7.9] | −2.2% [−5.2, +0.8] | −1.5% [−3.9, +1.0] |
| fuel | −1.7% [−11.1, +8.6] | −0.7% [−6.1, +5.0] | +2.2% [−4.6, +9.4] | −4.2% [−11.1, +3.3] |
| kotlin | +3.8% [+1.8, +5.8] | −0.3% [−1.9, +1.3] | −3.5% [−12.0, +5.9] | −0.2% [−2.1, +1.8] |
| compile | +0.8% [−2.2, +3.9] | +1.2% [−1.5, +4.0] | +0.5% [−3.6, +4.8] | −2.5% [−5.7, +0.8] |
| layout | −0.8% [−4.2, +2.7] | +6.4% [−4.0, +17.9] | +0.5% [−6.7, +8.2] | −0.5% [−5.2, +4.5] |
| scroll | +1.1% [+0.3, +1.8] | −0.5% [−2.0, +0.9] | +1.5% [−2.8, +6.0] | −4.3% [−12.7, +5.0] |
| suspend | +9.5% [+5.8, +13.2] | −2.3% [−3.9, −0.7] | +2.5% [+0.7, +4.3] | +0.9% [−1.0, +2.8] |
| state | −14.0% [−16.0, −11.9] | +0.8% [−0.1, +1.7] | +0.6% [−7.2, +9.1] | −1.8% [−5.8, +2.4] |
| mixed | −44.9% [−48.5, −41.1] | −1.9% [−5.1, +1.4] | −38.5% [−44.9, −31.4] | +1.7% [−2.2, +5.7] |

The common dispatcher reproduced the JVM CoreMark and state improvements
and the JVM Kotlin/WASI and simple suspension penalties. On both hosts
the D/C intervals for mixed arithmetic included zero. Kotlin/WASI,
scrolling and simple suspension used only `PAIR_I32` among the seven
additional forms.

The last block had more variability. In each of the first two blocks
3 of 288 warm processes exceeded the median for their host, guest and
variant by over 10%. In the last block 72 did. The medians used all
twelve rounds in this series. The primary series had 1, 1 and 2 such
processes. All estimates retain all processes.

An independent twelve-round repeat used the same two dispatcher binaries.
All 1,728 measured processes matched the original guest results, snapshot
bytes and per-variant cache counters. The three blocks had 124, 128 and
47 warm processes over 110% of their cell median. One JVM process reached
26.2 times its median. C/A still reduced mixed arithmetic time by 45.7%
[−51.2, −39.6] on JVM and 34.2% [−36.5, −31.9] on Native. For CoreMark
the changes were −11.3% [−21.1, −0.3] and −4.3% [−13.6, +5.9].
All other C/A intervals included zero. D/C showed an apparent 5.6%
JVM improvement even for layout, which executed no register code.
The repeat gives little evidence about small effects.

### I32 arithmetic pairs

A separate build shared C's handlers and varied only the planner's
eligibility test for `PAIR_I32`. **None** rejects every such pair.
**Reg** accepts two register operations. **Lit** accepts a pair with at
least one immediate. The other six extra forms remained eligible. A
rejected match can expose another match. Hits count dynamic executions
with both shapes allowed, the reference for all the changes below.

An eight-round pilot used four 700 ms warmups and five 700 ms samples.
JVM `suspend` varied from 33 to 994 µs per call. A second series fixed
the invocation count per interval to one second divided by the primary
C median for each guest and host, rounded up. It used five warmups and
five measurements. JVM `suspend` then varied from 33 to 57 µs. Both
series used the four balanced orders twice and kept all 448 warm
processes each. The table shows the fixed-work series with approximate
95% intervals for None.

| Guest | Reg hits | Lit hits | JVM none | Reg | Lit | Native none | Reg | Lit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| coremark | 291,688 | 626,575 | +6.4% [−1.7, +15.3] | +5.2% | +2.5% | −4.0% [−12.5, +5.3] | −7.8% | +8.7% |
| fuel | 291,688 | 626,575 | −2.9% [−21.1, +19.6] | −7.9% | −2.4% | −0.3% [−7.8, +7.8] | −0.8% | −2.1% |
| kotlin | 1,370 | 4,814 | −3.6% [−11.3, +4.7] | −3.4% | −4.4% | −3.2% [−11.8, +6.3] | 0.0% | −4.1% |
| compile | 172 | 72 | −3.1% [−11.8, +6.5] | −4.2% | −5.1% | −5.2% [−13.8, +4.3] | −1.2% | +1.7% |
| scroll | 1,428 | 476 | +9.1% [+0.4, +18.5] | +5.4% | −4.8% | −0.9% [−7.4, +6.1] | −7.1% | −5.6% |
| suspend | 3,428 | 3,428 | −7.5% [−10.6, −4.4] | +8.8% | −2.3% | +0.8% [−13.1, +16.8] | +3.1% | +3.4% |
| state | 0 | 0 | −0.6% [−9.3, +9.0] | −1.2% | −1.5% | −6.2% [−16.4, +5.2] | −9.5% | −5.4% |

On JVM, removing every pair saved time in `suspend` and cost time in
`scroll`. Whole-process CPU time changed by −6.0% [−9.3, −2.6] and
+1.4% [−0.2, +3.1], respectively. CPU includes startup and warmup.
Interpret the elapsed differences with care. The pilot did not reproduce
either effect and the Native control `state` varied even with identical
code. In the fixed-work series 100 of 448 warm processes took over 110%
of their cell median. These runs give little support for a blanket filter
on immediates or registers.

The 4,814 immediate pairs in Kotlin/WASI all implement sign extension
with `i32.shl 24` followed by `i32.shr_s 24`. A prototype folded adjacent
matching shifts by 24 or 16 into `i32.extend8_s` or `i32.extend16_s`.
It preserved the original cost and peak. On JVM each arm passed 18,144
checks across 1,296 programs. The prototype ran eight fixed-work pairs
on both hosts for Kotlin/WASI, compilation, scrolling and CoreMark.
Encoded bytes stayed constant because C already combined the shifts.
None of the eight warm time intervals excluded zero. Kotlin/WASI CPU
time changed by 0.0% [−2.1, +2.1] on JVM and 0.0% [−0.7, +0.7] on
Native. The extra lowering rule was left out.

### Profiled pair handlers

A prototype counted `PAIR_I32` signatures in a separate JVM replay.
The key comprises both Wasm opcodes, operand order and two immediate
flags. It excludes literal values and register numbers. The generator
took every signature with at least 1% of the pairs on the second call
of any training guest and composed two expressions from
[the scalar operators](../wasm-core/src/io/heapy/kwasm/ir/I32Numeric.kt).
The selector put a six-bit index in the unused high bits of the header.
Zero kept the generic handler. Register programs stayed the same length.

The 13 generated handlers covered 917,926 of 918,263 pairs in CoreMark,
6,166 of 6,184 in Kotlin/WASI and every pair in scroll and suspend.
The held-out compiler guest used them for 122 of 244 pairs. Neither
state nor mixed executed a pair. A JVM check exercised all 131,072
selector keys and compared 100,000 evaluations per generated handler
with the generic path. All results matched.

The experiment used C's schedule, five warmups and five measured
intervals with counts fixed as in the pair filter experiment. Two arms
of the same binary selected either zero tags throughout or the profiled
tags. The other arms used ordinary C and C with pair selection disabled.
Compared with ordinary C, the prototype including the selector switch
added 5,430 uncompressed JVM class bytes and 320 Native executable bytes.

Eight balanced rounds ran 512 warm processes. Every time interval for
tagged versus generic dispatch included zero. On CoreMark the estimated
changes were −2.5% [−11.1, +6.9] on JVM and −10.2% [−21.7, +3.0] on
Native. The compiler guest measured +3.8% [−16.7, +29.3] and −3.7%
[−14.4, +8.4]. Whole-process CPU time on Native fell by 3.1% for suspend
but also by 5.8% for state where no tags could fire.

System load varied widely. 230 processes exceeded 110% of their cell
median. Against ordinary C only JVM suspend had a warm interval excluding
zero, −11.4% [−20.7, −1.1]. Its same-binary comparison was −3.2%
[−15.0, +10.2]. The results do not establish an advantage for the extra
dispatch. C retains the generic arithmetic pair.

## Length of arithmetic chains

The `mixed` loop uses several consecutive conversions and operations on
`i64`, `f32` and `f64`. In C, using the spare word of a wide pair for a
third operation and reusing a repeated unary input cut dispatches from
45,080 to 32,791. Code shrank from 432 to 384 bytes, packed sites from
272 to 240 bytes. Both plans used 112 bytes of scratch.

| Host | Pairs, ms | Up to three, ms | Paired Δ, 95% interval |
| --- | ---: | ---: | ---: |
| JVM | 0.22542 | 0.16086 | −28.6% [−29.2, −28.1] |
| Native | 0.23762 | 0.22810 | −4.0% [−4.4, −3.7] |

This comparison used eight balanced pairs, four 700 ms warmups and five
700 ms samples. The newer build also included the field-path handler.
The guest has no GC instructions and used no interpreter fusions.

### Loads and independent arithmetic

The [selector](../wasm-core/src/io/heapy/kwasm/ir/RegisterChains.kt)
can merge a load and its first use with a second chain that consumes
the result in its second or third operation. The load stays first, so
the VM can retry a fault before executing any arithmetic. This cut the
mixed loop to 348 bytes of code and 216 bytes of sites. The [numeric
dispatch](../wasm-core/src/io/heapy/kwasm/ir/WideNumeric.kt) also moved
the eight prefixed saturating conversions into a separate function.
This keeps the main opcode range dense in all builds.

These are exploratory comparisons against the three-operation version
of C. Each used the same guest, four balanced rounds, four 700 ms
warmups and five 700 ms samples per process. Changes are paired with
approximate 95% intervals.

| Host | Baseline ms | Separate conversions | Separate conversions and load trees |
| --- | ---: | ---: | ---: |
| JVM | 0.16019 | −0.2% [−2.0, +1.6] | −6.4% [−9.0, −3.7] |
| Native | 0.22702 | −20.2% [−21.3, −19.0] | −35.7% [−36.7, −34.7] |

## Reading fields in the common interpreter

The [field-path fusion](../wasm-core/src/io/heapy/kwasm/ir/Fusion.kt)
preserves the live receiver and retries a failed cast or null access from
the first source PC. It applies to all four variants. A separate comparison
held schedule C and the guest binaries fixed, changing only this fusion.
It used eight paired rounds in balanced order, four 600 ms warmups and five
600 ms samples, with a separate cold process per cell. The changes below
include approximate 95% intervals.

| Guest | Warm ms before → after | Warm Δ | Setup Δ | Warm peak RSS Δ |
| --- | ---: | ---: | ---: | ---: |
| JVM Kotlin/WASI | 58.50 → 57.44 | −2.0% [−3.6, −0.4] | −0.5% [−1.1, +0.1] | +3.3% [+1.8, +4.7] |
| Native Kotlin/WASI | 144.28 → 135.33 | −6.2% [−6.7, −5.8] | −6.3% [−10.9, −1.4] | 0.0% [−0.1, 0.0] |
| JVM compile | 7.980 → 7.685 | −4.0% [−4.6, −3.3] | +1.7% [+1.0, +2.5] | 0.0% [−1.9, +1.9] |
| Native compile | 20.01 → 18.91 | −5.7% [−6.3, −5.2] | −4.0% [−7.6, −0.1] | 0.0% [−0.1, 0.0] |

Fusion tables grew by 4,836 bytes for Kotlin/WASI and 13,031 bytes for
compile. Register code, scratch, IR and guest heap sizes stayed identical.
Peak process RSS on the JVM includes the JIT compiler and its allocations.

### Short calls

The [call planner](../wasm-core/src/io/heapy/kwasm/ir/InlinePlan.kt)
also recognizes global reads, an early return on zero, array lengths
and field reads guarded by a null check. The guards reread mutable
values on each call. Misses, possible traps and short fuel slices take
the full guest call path.

This pilot used schedule C with field paths enabled, four balanced
rounds, three 550 ms warmups and four 550 ms samples. The baseline
already handled argument projections and simple field getters.
The global and field columns isolate the two additions. The last
column gives their joint change and approximate 95% interval.

| Guest | Baseline ms | Globals | Fields | Both |
| --- | ---: | ---: | ---: | ---: |
| JVM Kotlin/WASI | 57.22 | −4.2% | +1.4% | −2.9% [−3.5, −2.2] |
| Native Kotlin/WASI | 134.95 | −4.8% | +0.8% | −4.3% [−4.8, −3.7] |
| JVM compile | 7.790 | −1.3% | −2.6% | −6.5% [−9.2, −3.9] |
| Native compile | 18.90 | −4.0% | −4.2% | −7.6% [−8.7, −6.6] |
| JVM scroll | 0.11168 | +0.1% | 0.0% | +0.2% [−0.4, +0.8] |
| Native scroll | 0.23575 | −0.1% | +1.0% | −0.3% [−0.7, +0.1] |

### Getters inside a null guard

The bindgen Kotlin/WASI guest calls two small local getters around a
null check. An exploratory build verified their bodies at call time.
A separate candidate recognized an in-bounds index check with a cold
failure arm. Both used the same register schedule C. Each comparison
used four balanced rounds, four 600 ms warmups and five 600 ms samples.
The getter column includes the approximate 95% interval.

| Guest | Before ms | Index | Getters | Both |
| --- | ---: | ---: | ---: | ---: |
| JVM Kotlin/WASI | 58.09 | +0.7% | −11.7% [−12.7, −10.7] | −13.2% |
| Native Kotlin/WASI | 131.60 | −1.2% | −9.9% [−11.1, −8.7] | −9.2% |
| JVM compile | 7.461 | +0.2% | +0.5% [−2.3, +3.3] | −0.1% |
| Native compile | 18.01 | −0.8% | −1.1% [−1.8, −0.4] | +0.6% |
| JVM CoreMark | 111.79 | −0.3% | −0.1% [−2.6, +2.4] | −0.7% |
| Native CoreMark | 188.44 | −1.6% | −0.3% [−1.9, +1.3] | +1.4% |
| JVM scroll | 0.11282 | +0.7% | +5.7% [−9.9, +24.0] | +0.6% |
| Native scroll | 0.24312 | −1.0% | −0.7% [−1.5, +0.1] | +1.5% |

The index check showed little benefit beyond the existing register
plan. The selected implementation resolves both getters while building
the plan. It retains the frame and local limits, the two signal polls
and the countdown after the final call. The [checks](../wasm-core/test/wasm/core/InlineGetterTest.kt)
cover all combinations of explicit returns, every fuel prefix, live
field mutation, imported functions and the nested fault PC.

On the second Kotlin/WASI invocation the JVM took this path 36,322
times. Each hit replaced two getter calls. Entries into the guest call
dispatcher fell from 490,376 to 417,732. The C register loop executed
274,205 rows in both builds.

The final implementation was compared with the same C build before
this change. Eight pairs in balanced order across all nine guests used
four 700 ms warmups and five 700 ms measurements. The table shows
Kotlin/WASI. No other warmed workload showed an increase with an
interval excluding zero.

| Metric | Before ms | After ms | Paired change |
| --- | ---: | ---: | ---: |
| JVM first call | 1,004 | 1,062 | +6.1% [+5.6, +6.6] |
| JVM through first call | 2,931 | 2,974 | +2.1% [+1.6, +2.6] |
| JVM warm | 56.11 | 50.28 | −10.6% [−11.8, −9.3] |
| Native first call | 136.86 | 121.82 | −11.1% [−11.9, −10.2] |
| Native through first call | 244.52 | 226.94 | −7.8% [−11.0, −4.6] |
| Native warm | 129.32 | 115.18 | −11.0% [−11.6, −10.4] |

## Fuel checkpoints

The [meter](../wasm-core/src/wasm/core/ExecutionMeter.kt) caches the
maximum accrued cost that still leaves a full interval. This avoids
reading the shared balance on every backedge. All four variants still
check for pending signals and publish the exact burn on exit.

The pilot compared schedule C with and without this change in four
balanced rounds, four 650 ms warmups and five 650 ms samples. The last
column shows the paired change and approximate 95% interval.

| Guest | Before ms | After ms | Warm Δ |
| --- | ---: | ---: | ---: |
| JVM fuel | 125.28 | 113.78 | −9.3% [−9.8, −8.9] |
| Native fuel | 195.19 | 190.13 | −2.6% [−3.2, −2.1] |
| JVM suspend | 0.09297 | 0.09342 | +0.7% [−0.3, +1.7] |
| Native suspend | 0.36605 | 0.36606 | −0.1% [−1.6, +1.4] |

## Numeric globals

A pilot compared two additional VM handlers for global reads and writes
with using existing moves and binding each global to a register on entry.
The latter permits direct calls to read-only plans. Both publish changes
at every exit. The control ran these functions in the interpreter.
All builds used C and the same guests, four balanced rounds, four 700 ms
warmups and five 700 ms samples. Changes are relative to the control.

| Guest | Control ms | Handlers | Registers, 95% interval |
| --- | ---: | ---: | ---: |
| JVM state | 0.29077 | −19.2% | −18.7% [−22.4, −14.8] |
| Native state | 0.81653 | −16.6% | −20.6% [−21.0, −20.2] |
| JVM coremark | 108.02 | +2.5% | +0.6% [+0.2, +0.9] |
| Native coremark | 183.39 | +1.1% | 0.0% [−0.2, +0.2] |
| JVM fuel | 113.06 | +0.8% | 0.0% [−0.9, +0.9] |
| Native fuel | 190.17 | −0.6% | −0.2% [−0.9, +0.4] |

The selected design keeps the dispatch loop unchanged. A fourth build
also used registers but disabled direct calls for any global access.
It saved 18.1% on JVM state and 19.8% on Native state.

## Loop re-entry after suspension

A register exit restores guest instructions at the unpaid PC. Replaying
the remainder of the current iteration reaches a loop header with known
arguments. Each active loop in the resumed frame can start a register
plan at its first backedge after the poll. This costs a second plan in
the original store. A newly restored store builds only the loop plan.

Four balanced rounds using C, four 700 ms warmups and five 700 ms samples
compared this policy with finishing the loop in the interpreter.
The last column reports the paired change and approximate 95% interval.

| Guest | Before ms | After ms | Warm Δ |
| --- | ---: | ---: | ---: |
| JVM suspend | 0.09310 | 0.03457 | −62.9% [−63.0, −62.7] |
| Native suspend | 0.36574 | 0.15947 | −56.4% [−57.0, −55.7] |
| JVM state | 0.23830 | 0.06333 | −73.6% [−75.2, −71.9] |
| Native state | 0.64770 | 0.17080 | −73.6% [−73.8, −73.4] |
| JVM coremark | 109.11 | 108.14 | −0.8% [−1.6, 0.0] |
| Native coremark | 183.84 | 183.75 | 0.0% [−0.6, +0.6] |
| JVM fuel | 112.91 | 113.65 | +0.7% [−0.2, +1.5] |
| Native fuel | 189.15 | 192.13 | +1.6% [+1.2, +2.0] |

One attempt per store and retrying every metered backedge had similar
suspension times. A store-wide flag can be spent on an inner loop.
Retrying on every iteration repeats a failed guard. Keeping the hint on
the active control avoids both cases and leaves snapshots unchanged.

## Source position storage

The register VM originally kept each position in a separate object,
including the scope reference and small operand maps. Packing the five
integers into a `LongArray`, keeping scope references separately and
putting operand maps in the code buffer reduced **retained heap**. These
measurements include the plans, their scopes and all arrays. They use
all eligible functions and loops, including cold ones.

| Guest | Plans | JVM before → after, KiB | Native before → after, KiB |
| --- | ---: | ---: | ---: |
| CoreMark | 54 | 60.9 → 33.5 | 155 → 88 |
| Kotlin/WASI | 77 | 68.7 → 45.7 | 115 → 79 |
| Compiler and UI | 56 | 56.4 → 37.2 | 101 → 70 |

This isolated test used schedule A and the same three guest files on
both sides, including an earlier 4,172-function compiler and UI build.
Each process kept a single decoded module and independent copies of its
complete set of plans alive through collection. The per-set estimate is
the difference in live bytes divided by the difference in copies. Corretto
17 with Serial GC used 32 and 288 copies. Kotlin/Native used 32 and 2,080.
Repeating the calculation for the upper half of the range changed the JVM
estimates by less than 10 bytes and the Native estimates by up to 5 KiB.

## Kotlin 2.5.0 value classes

The [experimental full value classes](https://kotlinlang.org/docs/whatsnew25.html#full-value-classes)
support multiple immutable fields. [KEEP-0454](https://github.com/Kotlin/KEEP/blob/main/proposals/KEEP-0454-better-immutability-value-classes-MFVC.md)
leaves representation optimizations to future work. With `-Xfull-value-classes`
on `:core` alone, Kotlin 2.5.0 rejected its pre-release declarations when
compiling `:wasi`, `:snapshot` and `:bindgen-runtime`. The prototype enabled
the flag on consumers too. The normal build keeps the flag off.

With the existing packed types in schedule C, enabling just the flag
changed one byte in each of the 480 JVM class files in `:core`. Reading
the Kotlin metadata with ASM showed `xi` gained `0x02` in every class.
All JVM instruction bytes were unchanged. The Native executables had
the same file size but different machine code, so that conclusion is
specific to JVM.

Run `bash benchmarks/tools/value-classes/run.sh` with Kotlin 2.5.0 on PATH.
Set `KOTLINC_NATIVE` or `JAVA` to select a compiler or JDK. The
[probe](tools/value-classes/Probe.kt) compares the two 32-bit fields of
an IR instruction and the five integer fields of a register source site.
Subtracting sizes at 1,048,576 and 2,097,152 elements in fresh processes
estimates the marginal bytes per element. JVM
uses the allocating thread's byte counter. Native measures live heap
bytes after collection with the array still reachable.

| Storage | Corretto 17 arm64 | Kotlin/Native release macOS arm64 |
| --- | ---: | ---: |
| `LongArray` with inline accessors | 8 | 8 |
| `Array<Packed>` with one inline `Long` | 28 | 32 |
| Full value class array, two `Int` fields | 28 | 32 |
| Data class array, two `Int` fields | 28 | 32 |
| Full value class array, five `Int` fields | 36 | 48 |
| Data class array, five `Int` fields | 36 | 48 |

The full value class arrays use the same space as data class arrays on
both targets. The five-field form costs 4.5× as much as the packed
source site on JVM and 6× as much on Native. Keep packed primitive arrays
for instruction and register storage. Repeat this probe if a compiler
adds flattened arrays or specializes generic storage.

For a control, pass `-Xbinary=pagedAllocator=false` to the same script.
With [per-object allocation](https://kotlinlang.org/docs/native-memory-manager.html#disable-allocator-paging)
Native reported 8 bytes for the primitive array, 40 for the boxed
inline and two-field forms, and 56 for both five-field forms. The
allocator affects the absolute figures. Neither allocator showed a
storage advantage over data classes.

### Runtime prototypes

The prototype comparison used schedule A and the same three WebAssembly
files in all builds. Each column enabled the experimental flag throughout
the dependency chain.

- **Packed** kept all existing single-field classes and primitive arrays.
- **Exits** split `RegisterExit`, `RegisterCaller`, `RegisterTarget` and
  `ScalarTransfer` into their fields, retaining the packed code and scratch
  arrays. On JVM the leaf loop returned a `RegisterExit` reference in place
  of a primitive `long`.
- **Decode** split `IrInstruction` into a descriptor and an immediate.
  Reading an instruction from `LongArray` constructed this value.
- **Array** used the same two-field type in `Array<IrInstruction>`.

JVM thread allocations in bytes per warmed invocation, rounded to the
nearest byte. A separate run sampled `ThreadMXBean` at interval boundaries
on the thread executing the guest. The table shows medians of four
350 ms intervals after four warmup intervals. These bytes include host
objects and transient allocations. They differ from guest heap and RSS.

| Guest | Packed | Exits | Decode | Array |
| --- | ---: | ---: | ---: | ---: |
| CoreMark | 14,395 | 3,514,651 | 93,274,507 | 14,395 |
| Kotlin/WASI | 3,939,581 | 5,595,724 | 82,582,519 | 3,939,581 |
| Compile | 2,627,973 | 2,762,381 | 12,750,569 | 3,178,653 |
| Scroll | 37,064 | 48,488 | 215,624 | 37,064 |

With the flag off, the packed control matched those four allocation
counts. The 476 calls in `scroll` account for exactly 476 extra 24-byte
objects in the Exits build. Caching object arrays avoids repeated boxing
on cache hits, but retains each element for the life of the cache.

The local screening run on an Apple M4 Max used four balanced process
orders, three 500 ms warmups and four 500 ms measurements. All 192
processes agreed with the single-step references. Changes below are
paired geometric means relative to Packed, with the same code selection.
The short warmup left JVM suspension timings sensitive to compilation.
The experiment preceded packing the source positions.

| Guest | Packed ms | Exits | Decode | Array |
| --- | ---: | ---: | ---: | ---: |
| JVM CoreMark | 116.68 | +0.0% | +8.4% | +0.9% |
| JVM Kotlin/WASI | 57.96 | +0.8% | +17.2% | +1.1% |
| JVM compile | 7.800 | +1.0% | +16.1% | +4.9% |
| JVM scroll | 0.1103 | +2.5% | +12.2% | −3.2% |
| JVM suspend | 0.1588 | −2.1% | +224.2% | +0.6% |
| JVM mixed | 0.2947 | 0.0% | +0.2% | −0.1% |
| Native CoreMark | 186.57 | +1.7% | +19.5% | −1.5% |
| Native Kotlin/WASI | 143.53 | +0.2% | +17.0% | −0.5% |
| Native compile | 19.66 | −0.3% | +15.7% | +0.5% |
| Native scroll | 0.2339 | +2.5% | +41.1% | −2.2% |
| Native suspend | 0.3612 | −0.3% | +66.5% | +1.8% |
| Native mixed | 0.2707 | +4.2% | −3.2% | +4.5% |

For Decode, the paired 95% intervals on Kotlin/WASI were +14.5% to +20.0%
on JVM and +16.2% to +17.9% on Native. None of the three prototypes
resolved a speedup for mixed arithmetic on either host. Keep packed
single-field accessors for both dispatch and return values.

The [SSA builder](../wasm-core/src/io/heapy/kwasm/ir/ScalarGraph.kt)
uses mutable rows, labels and join inputs while resolving definitions
and relocating branches. Full value classes require immutable fields.
Changing these records would also change how the passes update the graph.
Keep identity for `ScalarScope` and `BodyId`. Different modules can use the
same body ordinal, and fusion checks ownership with `===`. A description
like [`BranchTarget`](../wasm-core/src/io/heapy/kwasm/ir/StackMaps.kt)
could use value semantics if structural equality became useful. Its list
would still be a reference. The experiments here isolate storage and
access in the immutable IR and encoded program.

### Five-field source positions

A second experiment used the final register VM with schedule C.
All builds enabled the experimental flag. **Packed** returned the
single-field `RegisterSite` from a `LongArray`. **Decode** created a
five-field value class on each lookup in the same array. **Value array**
and **Data array** kept instances with the same five fields in a reference
array. Each build admitted the same programs and retained separate scope
references. The cache budget was fixed at the packed size for comparison.
The standalone probe above measures the actual array sizes.

On the JVM the packed getter returned a primitive `long`. All three other
getters returned a `RegisterSite` reference. This alone did not predict
allocation rates after JIT compilation. The table shows bytes allocated
on the calling thread per operation, using the same `ThreadMXBean` probe.
Each process had four warmups and four measured intervals, with the
invocation count fixed per interval. Take the median within each process,
then the median across four balanced process orders.

| Guest | Invocations per interval | Packed | Decode | Value array | Data array |
| --- | ---: | ---: | ---: | ---: | ---: |
| CoreMark | 4 | 14,388 | 14,388 | 14,388 | 14,388 |
| Fuel | 4 | 14,532 | 14,676 | 14,532 | 14,532 |
| Kotlin/WASI | 20 | 3,931,361 | 3,931,361 | 3,931,361 | 3,931,361 |
| Mixed | 2,300 | 664 | 664 | 664 | 664 |
| Suspend | 10,000 | 22,160 | 22,288 | 22,272 | 22,272 |
| State | 6,000 | 28,328 | 28,328 | 28,496 | 28,496 |

The suspension cases build a new store with a fresh loop plan on every
invocation. The other cases reuse their existing plans. Caching these
sites in objects added equal allocation costs for both class kinds.

The timing run used eight balanced rounds, five warmups and five measured
intervals with counts fixed from C. It covered all guests except layout.
Of 512 warm processes, 148 took over 110% of their cell median. The
table compares decoding a five-field value on each access with the
packed accessor on Native. CPU includes process startup and warmup.

| Guest | Warm time | Process CPU time |
| --- | ---: | ---: |
| CoreMark with fuel | +23.3% [+3.6, +46.7] | +22.2% [+10.5, +35.3] |
| Suspend | +17.2% [−1.6, +39.5] | +14.1% [+8.5, +20.1] |
| State | +31.5% [+12.8, +53.4] | +17.8% [+10.9, +25.0] |

On JVM the intervals for Decode versus Packed included zero in all
eight workloads. Value array reduced Kotlin/WASI time by 9.2% [−15.0,
−3.0] against Packed, with a CPU change of −2.7% [−6.0, +0.8]. Against
Data array the same time comparison was −8.1% [−21.6, +7.6]. All 16
warm time intervals comparing the two object arrays included zero.
Keep the packed representation. It uses less memory and avoids the
cost of constructing a value at each Native checkpoint.
