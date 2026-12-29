# Whole-loop AOT on JVM and Kotlin/Native

**Keep the register VM as the default.** Enable a
[loop compiler](../../wasm-core/EXECUTION.md#optional-vector-kernels)
for workloads with measured reuse of a matching loop. The precompiled
loops saved 94.5% on JVM and 95.4% on Native in the warm SIMD add mixer.
The matcher found no candidates in the compiler-generated C mixer, CoreMark,
Kotlin/Wasm guests or pinned Core modules.

For a matching mixer on ARM64, prefer the Native NEON loop. On JVM, use
the portable Kotlin loop for short runs. In the [startup trials](#when-setup-pays-back)
the first repeatable Vector API advantage over Kotlin came at 8,192
calls to this guest. Leave it off for [CLI workloads](#cli-startup)
with no matching loop.

## Mixer

The 90-byte [guest](../fixtures/audio/Audio.kt) adds two streams of 8,192
samples per call. Each of 12 fresh processes per mode made one cold call,
then four warmup and seven measured intervals of 4,096 calls. First call
includes planning and any backend preparation (Emit). CPU counts are
billions of retired instructions per process.

| Host and mode | Warm µs | vs VM % [95% CI] | First ms | Emit ms | RSS MiB | CPU Ginst |
|---|---:|---:|---:|---:|---:|---:|
| JVM `vm` | 40.43 | — | 24.65 | — | 92.7 | 65.24 |
| JVM `profile` | 41.04 | +1.6 [+0.3, +3.0] | 23.00 | — | 90.2 | 68.42 |
| JVM `scalar` | 24.66 | −38.7 [−39.6, −37.8] | 16.72 | 0.468 | 90.2 | 41.23 |
| JVM `vector` | 21.69 | −46.8 [−47.4, −46.1] | 38.00 | 0.539 | 94.5 | 34.39 |
| JVM `generated` | 20.49 | −49.8 [−50.2, −49.3] | 41.36 | 4.12 | 95.9 | 33.97 |
| JVM `loop-kotlin` | 3.62 | −91.1 [−91.2, −90.9] | 16.90 | 0.603 | 90.2 | 12.14 |
| JVM `loop-vector` | 2.24 | −94.5 [−94.5, −94.4] | 36.08 | 0.456 | 94.4 | 9.94 |
| Native `vm` | 41.33 | — | 0.090 | — | 17.0 | 65.15 |
| Native `profile` | 40.92 | −0.5 [−1.4, +0.4] | 0.092 | — | 17.0 | 65.81 |
| Native `scalar` | 45.36 | +10.0 [+9.3, +10.7] | 0.097 | <0.001 | 17.0 | 72.35 |
| Native `neon` | 33.23 | −19.7 [−20.5, −19.0] | 0.089 | <0.001 | 17.0 | 46.05 |
| Native `generated` | 32.82 | −20.5 [−21.3, −19.7] | 191.4 | 191.2 | 37.9 | 45.41 |
| Native `loop-kotlin` | 11.92 | −71.2 [−71.4, −71.0] | 0.066 | <0.001 | 17.0 | 19.49 |
| Native `repin-neon` | 17.39 | −57.8 [−58.2, −57.4] | 0.072 | <0.001 | 17.0 | 19.12 |
| Native `pinned-neon` | 12.63 | −69.4 [−69.6, −69.3] | 0.066 | <0.001 | 17.1 | 11.47 |
| Native `loop-neon` | 1.89 | −95.4 [−95.5, −95.4] | 0.054 | <0.001 | 17.0 | 1.97 |

**JVM.** The Vector API loop saved 89.7% [89.5, 89.8] relative to the
single Vector API operation and 38.2% [37.2, 39.2] relative to the portable
Kotlin loop. Retired instructions fell 84.77% [84.76, 84.77] versus the VM.

**Native.** Moving iteration and bounds checks out of the VM while keeping
one pin and C call per vector saved 47.5% [46.8, 48.1] against `neon`.
Pinning the array once around the same Kotlin loop saved another
27.5% [26.8, 28.2]. Moving iteration and the interrupt poll into C saved
85.1% [85.0, 85.3] relative to that one-pin Kotlin loop. The C loop retired
96.98% fewer instructions than the VM.

**Code generation.** The generated expressions saved 5.6% [4.8, 6.4]
against the single Vector API operation and 1.0% [0.2, 1.7] against the
single NEON operation. They produced 309 classfile bytes or a 16,776-byte
shared library. The precompiled loops still saved 89.0% [88.9, 89.2] and
94.3% [94.2, 94.3] respectively against those expressions. This supports
shipping fixed loops. It leaves compilation of arbitrary code open.

**Profiling.** Basic counters added 4.88% [4.87, 4.88] retired instructions
on JVM and 1.01% [1.01, 1.01] on Native. JVM elapsed time rose
1.6% [0.3, 3.0]. The Native time interval includes zero. Keep profiling
opt-in and collect per-access traffic only during diagnostic runs.

## When setup pays back

The Vector API loop took 11.43 ms longer than the VM on the first JVM
call. Dividing by the warm saving of 38.19 µs predicts a return after
300 more calls. That estimate omits installation and warmup.

In two [fresh JVM series](LOOP-DATA.md#mixer-startup), 512 calls was
the first tested length at which the Vector API beat the VM. The
first series showed a 7.0% cost at 128 calls, then savings of 2.1%
at 512 and 14.4% at 1,024.

Against the portable Kotlin loop the first repeatable win was at
8,192 calls. The Vector API saved 1.2% [0.2, 2.2] there and 2.0%
[0.5, 3.5] in the [repeat](LOOP-DATA.md#repeated-startup-measurements).
At 4,096 calls it cost 2.1% more in the first series and the repeat
was inconclusive. The two longest series, 65,536 and 131,072 calls,
showed savings of 14.4% and 22.3%. These series exclude JVM launch
and resolve the incubator module in every arm.

On Native the NEON loop saved 39.0% on the first call and 59.1% over
two calls including installation (58.8% on repeat).

In a [second store](LOOP-DATA.md#reusing-a-shape) using the same
decoded module and hot code, the first NEON call saved 51.2% [47.7, 54.5]
against the VM. The first Vector API call in a second JVM store took
12.0% longer [1.5, 23.6]. A cache hit still requires planning and
binding the loop to the new store.

Use deployment-specific estimates of
[remaining work and cost](../../wasm-core/EXECUTION.md#profiling-and-tier-selection).
These measurements describe one input length and host.

## CLI startup

In [192 three-way CLI comparisons](LOOP-DATA.md#repeated-startup-measurements)
per host, the interval for the change in default launch time included
zero on both hosts. Opting in to the platform loops increased JVM time
by 9.3% [4.8, 13.9]. On Native the change was −0.2% [−0.6, +0.2].

A separate JVM check measured the combined cost at 12.3% [8.9, 15.9].
The module flag alone had no clear effect. Adding the vector jar to
the classpath cost 3.7% [1.8, 5.6] and installing the compiler cost
another 7.3% [4.4, 10.3]. These figures measure elapsed launch time.
Total CPU time changed by +0.1% [−0.4, +0.6] across the three steps.

## Other loop shapes

Each row measures 2,048 iterations. Arithmetic reads two 32 KiB buffers,
copy reads one, and fill writes a repeated 128-bit constant. All three
write 32 KiB. Platform means Vector API on JVM and the pinned C loop on
Native. The Native transfers share one implementation across ISAs.

| Workload | VM µs | Kotlin µs | vs VM % [95% CI] | Platform µs | vs VM % [95% CI] | Platform vs Kotlin % [95% CI] |
|---|---:|---:|---:|---:|---:|---:|
| JVM `sub` | 40.77 | 3.60 | −91.2 [−91.3, −91.1] | 2.21 | −94.6 [−94.6, −94.5] | −38.3 [−39.3, −37.4] |
| JVM `mul` | 43.34 | 3.98 | −90.8 [−90.9, −90.7] | 2.19 | −94.9 [−95.0, −94.9] | −44.4 [−45.1, −43.8] |
| JVM `copy` | 28.54 | 2.09 | −92.7 [−92.8, −92.6] | 1.70 | −94.0 [−94.1, −94.0] | −18.6 [−19.9, −17.1] |
| JVM `fill` | 24.31 | 1.96 | −91.9 [−92.0, −91.8] | 1.55 | −93.6 [−93.7, −93.4] | −20.8 [−23.4, −18.2] |
| Native `sub` | 41.60 | 11.80 | −71.5 [−71.8, −71.3] | 1.87 | −95.5 [−95.5, −95.5] | −84.3 [−84.3, −84.2] |
| Native `mul` | 41.24 | 11.93 | −71.1 [−71.3, −70.9] | 1.87 | −95.4 [−95.5, −95.4] | −84.3 [−84.4, −84.1] |
| Native `copy` | 31.12 | 6.85 | −78.0 [−78.1, −78.0] | 1.58 | −94.9 [−95.0, −94.9] | −76.9 [−77.1, −76.7] |
| Native `fill` | 30.13 | 6.74 | −77.5 [−77.8, −77.3] | 1.55 | −94.8 [−94.9, −94.7] | −77.0 [−77.4, −76.5] |

Both loop implementations beat the VM for every shape. On JVM the
portable copy and fill loops already saved 92.7% and 91.9% respectively
without an extra module. The Vector API saved a further 18.6% and 20.8%.

## Measurement protocol

Apple M4 Max, macOS 27.3, Kotlin 2.5.0 release builds, Liberica
17.0.20+10 with `-Xbatch` and the incubator module in every mixer arm.
Each pair of rounds uses a rotated order of fresh processes followed
by the reverse order. Times are medians of process medians.
Changes are geometric means of paired elapsed-time ratios with two-sided
95% Student t intervals on log ratios. They can differ from ratios of
column medians. Negative changes mean less time or work. CPU counts cover
the measured process, including startup, checks and in-process compilation.
They exclude the separate Clang process. Peak RSS includes the host runtime.

The mixer used register schedule C, load fusion, unit-cost instructions
and normal polling without fuel. Each process checked all 8,192 output
samples after the cold call and each interval. The timing processes
collected no kernel diagnostics except in the explicit profile arm.
A second store reused each compiled shape on its own memory. Metered Native
arithmetic keeps the poll and fuel ledger in Kotlin and calls C once per
vector under a single pin. Metered copies and fills run in Kotlin.

Each diagnostic call processed 2,048 vectors, read 65,536 bytes, wrote
32,768 and took 2,047 backedges. All recorded one register entry and zero
interpreter exits. Checks count range proofs for vector accesses. Foreign
calls count arithmetic operations or C loops, excluding management of the
interrupt flag.

| Mixer path | Kernel entries | Range checks | Guest pins | Kotlin → C | Flag pins |
|---|---:|---:|---:|---:|---:|
| VM with per-access diagnostics | 0 | 6,144 | 0 | 0 | 0 |
| Kotlin or JVM operation | 2,048 | 2,048 | 0 | 0 | 0 |
| Native operation | 2,048 | 2,048 | 2,048 | 2,048 | 0 |
| Native region, pin per vector | 1 | 1 | 2,048 | 2,048 | 0 |
| Native pinned region | 1 | 1 | 1 | 2,048 | 0 |
| Native C loop | 1 | 1 | 1 | 1 | 1 |
| Kotlin or JVM loop | 1 | 1 | 0 | 0 | 0 |

All leaf probes reported zero additional managed bytes at 100,000 and
1,000,000 vectors relative to the empty control. Native GC accounting has
page granularity. Code, recovery sites, scratch and binding budgets in
bytes were 120/64/48/0 for the VM, 84/48/32/56 for an expression and
84/48/32/96 for a loop. AOT emits no guest-specific machine code. Binding
budgets exclude object headers and the compiler's own cache.

## Coverage

[IR checks](../tools/ir-check/Check.kt) compared cached and uncached plans,
including the induction names, limit, instruction costs, encoded operations
and recovery sites. JVM and Native fingerprints agreed across 2,232 binaries
and 602,953 stack maps. Each source loop counts once, even when it also
appears in its enclosing function's plan.

| Source | Eligible loops | All loops |
|---|---:|---:|
| SIMD add, subtract, multiply, forward copy and constant fill | 5 | 5 |
| [Auto-vectorized C mixer](../fixtures/audio/mixer.c) | 0 | 1 |
| CoreMark | 0 | 68 |
| [WAT compilation and UI guest](../guest/src/wasmWasiMain/kotlin/Workloads.kt) | 0 | 617 |
| Linked Kotlin/WASI tests | 0 | 670 |
| Kotlin/WASI CLI | 0 | 37 |
| Scalar mixer, mixed arithmetic, suspended functions and Fibonacci | 0 | 4 |
| 2,217 binary module commands in the pinned Core corpus | 0 | 237 |

Across the scan, 5 of 1,639 loops qualified. In the
[timed diagnostics](LOOP-DATA.md#guest-coverage) all 2,048 iterations
of each matching call ran in one portable kernel.
After 12 warmup batches, the accelerated calls spent 20.8–34.7% of
their time inside the Kotlin kernel on JVM and 80.8–88.8% on Native.
These shares measure remaining work after reducing dispatch and
bounds checks. The other 13 guest cases spent zero time in kernels
on both hosts.

Apple Clang 21 at `-O3 -msimd128` unrolled the C mix by two. It adds
displacements explicitly, advances a negative byte index by 32 and
branches while nonzero. Its 1,023 taken backedges execute the same 8,192
sample additions as the 2,047 in the hand-written module. It needs a
different range and induction proof. With matching enabled,
[warm time](LOOP-DATA.md#warm-guest-timings) changed by +0.4% [−0.6, +1.3]
on JVM and −0.4% [−1.4, +0.6] on Native.

CoreMark executed 174,637 guest calls and 2,620,848 backedges per
100-iteration run on both hosts. The register VM entered 145,844 times
and exited to the interpreter 301 times. No execution entered a vector
kernel.
Portable loop matching changed warm time by −0.2% [−1.3, +0.9]
on JVM and +0.1% [−0.4, +0.5] on Native. A high
[backedge count](LOOP-DATA.md#guest-coverage) alone gives no reason
to enable these kernels.

In the [compiler, UI and server measurements](LOOP-DATA.md#compiler-ui-and-server-phases)
the Kotlin/Wasm guest that compiles WAT took 123 ms on its first JVM
call in a fresh store and 7 ms on the next. On Native it took 48 and
17 ms. On both hosts the intervals for the cost of enabling loop
matching included zero on both calls and in the
[repeat](LOOP-DATA.md#repeated-phase-timings).
The linked Kotlin/WASI tests entered 500,311 guest functions per
invocation. Matching changed warm time by −0.1% [−1.8, +1.6] on JVM
and −0.1% [−1.0, +0.7] on Native.

Both UI guests called the host 119 times per frame. Layout entered
guest functions six times and scrolling 482 times. With the VM the
first host callback took 3.33–3.62 µs on JVM and 5.92–6.64 µs on
Native. Neither workload entered a kernel.

The server guests left register code to park, restored a portable
image with empty caches and resumed with exact fuel. No change in
park, restore or resume time from enabling loop matching held across
both runs. For example, the first restored JVM stateful continuation
cost 6.8% more in the first comparison and 0.6% [−1.9, +3.1] on repeat.

## Profiling across guests

Basic counters added 2.6% [1.6, 3.6] to CoreMark time on JVM and
1.7% [1.2, 2.2] on Native. Corresponding [instruction counts](LOOP-DATA.md#retired-instructions)
rose 1.6% and 1.1%. Recursive Fibonacci entered a guest function
2,692,537 times per invocation. Counting those entries added 6.0%
[5.3, 6.8] on JVM and 2.9% [1.8, 3.9] on Native.

JVM timing depends on the driver and warmup. On the same add mixer
the [guest driver](LOOP-DATA.md#warm-guest-timings) measured
+15.9% [14.8, 17.0] with three warmup intervals and +15.8% [15.0, 16.7]
with [12 intervals](LOOP-DATA.md#longer-jvm-warmup). The standalone
mixer measured +1.6%. All three retired 4–5% more instructions.
After the longer warmup the counters added 14.6% to layout time and
2.6% to scrolling. Estimate per-call savings with profiling off.

## Default VM

The [main regression checks](LOOP-DATA.md#main-regression-checks)
compared the updated runtime against `db9bc2f` with profiling and
kernels off. None of the 15 JVM comparisons showed a slowdown
with a 95% interval above zero. Three Native host-call comparisons showed
slowdowns of 0.9–1.4%. With normal checkpoints, both
[repeats](LOOP-DATA.md#main-regression-repeats) included zero.
With checkpoints compiled out, a benchmark-only setting, host-to-guest
calls still cost 0.8% more [0.1, 1.4].

The [fixed-work study](LOOP-DATA.md#default-vm-versus-the-starting-revision)
found an 18.0% improvement on JVM and 11.8% on Native in the SIMD add
guest even without kernels. The AOT comparison uses this updated VM
as its reference.

Metered leaf functions now use a fixed register width and omit
self-call handling. With [the same driver](LOOP-DATA.md#isolating-jvm-recovery-costs)
on both JVM builds, stateful recovery improved by 9.8% after three
warmups and 27.3% [26.5, 28.0] after 12. The smaller suspension case
showed no clear change after three warmups and took 3.2% longer
[2.0, 4.5] after 12. On Native that case took 1.9% longer and
2.3% [0.7, 4.0] on [repeat](LOOP-DATA.md#sensitivity-checks).
The independent phase probe traced the smaller JVM slowdown to
parking and running the continuations. For the stateful case those
steps ran about 30% faster, outweighing a 0.86 µs increase in the
median time to create and restore a store.

With the original JVM driver and 12 warmups, WAT compilation took
1.3% longer [0.5, 2.1]. The linked Kotlin/WASI tests took 2.5% longer
[1.3, 3.6] in the [shorter repeat](LOOP-DATA.md#sensitivity-checks).
With the original driver after 12 warmups, the estimate was +1.5%
[−0.1, +3.1]. Repeats of fuel-metered CoreMark on both hosts also
gave intervals that included zero.

## Correctness and portability

The [checked tests](src/commonTest/kotlin/io/heapy/kwasm/study/BackendTest.kt)
cover all alignments, overlapping accesses, growth, imported memory, fuel
prefixes, pause, cancellation, restore and arithmetic wraparound. A forward
overlapping copy can observe its previous write. On a late trap both copy
and fill preserve earlier writes, whereas a failing Wasm bulk operation
writes nothing.
The [Native interrupt test](../../wasm-vector/src/nativeTest/kotlin/io/heapy/kwasm/vector/NativeInterruptTest.kt)
requests a pause just after Kotlin samples the signal. The C poll stops
the loop at its first backedge, and resume completes the remaining stores.

The [snapshot probe](../src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/LoopSnapshot.kt)
runs out of fuel five instructions into the iteration after 123 full vectors.
JVM and Native on both ARM64 and x64 produced the same 131,468 bytes
(SHA-256 `754e3111363115d923da4c8b0e491c29a61b75fc1341ec41df174c1ac2d3791d`).
Each resumed a foreign image on a store with empty caches, checked all
samples and finished with zero fuel. A second build installed platform
kernels on both stores and checked that capture followed one kernel
call. Across macOS ARM64, Linux ARM64 and emulated Linux x64, all five
platform images matched the portable image. Seven additional exchanges
passed, including resuming platform images without the vector library.

The [pinned Core corpus](../../wasm-tck/README.md#pinned-scheduled-conformance-gate)
passed 65,199 commands in each of the ordinary, stepped and deterministic
runs on JVM and macOS Native, with zero exclusions at execution time.
The 12 backend tests and the library tests (two on JVM, three on Native)
passed on JVM and Linux Native on both ARM64 and emulated x64, macOS
Native and the iOS simulator. Linux x64 ran once
with SSE2 and SSE4.1 and again with AVX2 available under QEMU. The iOS
device build was a compile check. The regular build passed JVM and
Android host tests on JDK 17 without the incubator module.

HotSpot emitted `add.4s`, `sub.4s` and `mul.4s` on ARM64 and `paddd`,
`psubd` and `pmulld` on x64. Native release loops contained packed add,
subtract and multiply on NEON, SSE2, SSE4.1 and AVX2.
The [C check](loop-test.c) tested every early exit with a store that raises
the interrupt flag on a chosen iteration. It passed with AddressSanitizer
and UndefinedBehaviorSanitizer on macOS and with all three x64 ISAs
under QEMU. All timings come from physical Apple silicon.

## Reproduce

Run the [kernel commands](README.md#reproduce) for the mixer. Stage the
other guests once for both builds. Each output directory must be new.

```bash
python3 benchmarks/tools/register_study.py build build/loop-binaries --only-c
./gradlew :samples-wasi-cli:compileProductionExecutableKotlinWasmWasi
cli=samples/wasi-cli/build/compileSync/wasmWasi/main/productionExecutable/kotlin/kwasm-samples-wasi-cli.wasm
mkdir -p build/loop-inputs
clang --target=wasm32 -msimd128 -O3 -nostdlib -c benchmarks/fixtures/audio/mixer.c -o build/mixer.o
wasm-ld --no-entry --export=buffer --export=mix build/mixer.o -o build/loop-inputs/mixer.wasm
python3 benchmarks/vector-study/workloads.py build/loop-binaries build/loop-results \
  --rounds 12 --java "$JAVA_HOME/bin/java" --cli "$cli" --mixer build/loop-inputs/mixer.wasm

for guest in audio audio-simd sub-simd mul-simd copy-simd fill-simd suspend state mixed fib; do
  build/loop-binaries/C/native "$guest" wasm | xxd -r -p > "build/loop-inputs/$guest.wasm"
done
bash benchmarks/tools/ir-check/run.sh build/loop-inputs/*.wasm build/loop-binaries/*.wasm "$cli"
```

The C control is optional. With the Kotlin/Native LLVM distribution
substitute `lld -flavor wasm` for `wasm-ld`.
Add `--baseline /path/to/earlier-binaries` to `workloads.py` for the extra
comparison. Supply `--guests /path/to/loop-binaries` when staging the
earlier checkout to keep guest bytes fixed.

To include the pinned corpus, run the [Core gate](../../wasm-tck/README.md#pinned-scheduled-conformance-gate)
and repeat the IR check with the binary `module` commands. Other commands
include deliberately invalid modules.

```bash
python3 - <<'PY' > build/loop-modules.txt
import json
from pathlib import Path
for f in sorted(Path("wasm-tck/build/generated/tck").rglob("*.json")):
    for cmd in json.loads(f.read_text())["commands"]:
        if cmd["type"] == "module" and cmd["filename"].endswith(".wasm"):
            print(f.parent / cmd["filename"])
PY
test "$(wc -l < build/loop-modules.txt)" -eq 2217
bash benchmarks/tools/ir-check/run.sh build/loop-inputs/*.wasm \
  build/loop-binaries/*.wasm "$cli" $(cat build/loop-modules.txt)
```

The [driver](workloads.py) also exchanges snapshots in both directions.
For a different architecture, run the staged register study's
`loop-snapshot` command, decode its hexadecimal stdout into a binary file
and pass that file to `loop-snapshot <file>` on the receiving host.
To repeat with platform loops, add a `:vector` dependency to
`:benchmarks` in a separate build, enable `-Pkwasm.vector=true` and
install the platform compiler in the probe before instantiation and
restore. Add `--add-modules=jdk.incubator.vector` on JVM.
