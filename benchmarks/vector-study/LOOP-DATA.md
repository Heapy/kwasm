# Whole-loop AOT measurements

These are the paired results behind the [AOT decision](LOOPS.md).
The [measurement protocol](LOOPS.md#measurement-protocol) describes
the host and statistics. Unless indicated, each row compares 12 pairs
of independent processes. Negative changes mean less time or work.
Intervals apply to individual comparisons and have no correction for
multiple comparisons.

## Mixer startup

Each series includes creation and installation of the compiler, the cold
call and all remaining calls. It excludes module decode, link, input setup
and verification. Each row starts new processes, so a longer series can
have a lower median on a tiered JVM. SIMD uses Vector API or NEON.
All three JVM arms load the incubator module. The
[CLI follow-up](#repeated-startup-measurements) separates the cost of
resolving it at launch from the cost of installing a kernel compiler.

| Host | Calls | VM ms | Kotlin ms | vs VM % [95% CI] | SIMD ms | vs VM % [95% CI] | SIMD vs Kotlin % [95% CI] |
|---|---:|---:|---:|---:|---:|---:|---:|
| JVM | 2 | 24.51 | 18.70 | −23.9 [−24.5, −23.2] | 42.79 | +75.5 [+71.9, +79.2] | +130.5 [+125.7, +135.5] |
| JVM | 4 | 26.01 | 20.27 | −22.4 [−24.9, −19.8] | 52.86 | +102.2 [+94.5, +110.3] | +160.6 [+152.4, +169.0] |
| JVM | 8 | 37.78 | 23.62 | −38.4 [−40.0, −36.8] | 55.76 | +46.2 [+44.4, +48.0] | +137.3 [+132.6, +142.0] |
| JVM | 32 | 55.21 | 47.20 | −14.3 [−15.5, −13.0] | 59.92 | +9.5 [+7.4, +11.6] | +27.7 [+24.5, +31.0] |
| JVM | 128 | 74.23 | 72.99 | −2.7 [−4.5, −0.9] | 79.75 | +7.0 [+4.6, +9.4] | +9.9 [+8.4, +11.5] |
| JVM | 512 | 129.2 | 119.9 | −7.3 [−8.2, −6.5] | 127.3 | −2.1 [−2.9, −1.2] | +5.7 [+4.8, +6.5] |
| JVM | 1024 | 153.0 | 125.3 | −17.3 [−18.9, −15.6] | 130.2 | −14.4 [−16.0, −12.7] | +3.5 [+1.3, +5.7] |
| JVM | 2048 | 204.1 | 139.5 | −31.9 [−32.9, −30.9] | 142.5 | −29.9 [−31.4, −28.3] | +3.0 [+1.5, +4.6] |
| JVM | 4096 | 390.5 | 250.4 | −36.0 [−36.8, −35.3] | 256.0 | −34.7 [−35.6, −33.7] | +2.1 [+1.1, +3.2] |
| JVM | 8192 | 651.2 | 361.4 | −44.3 [−44.7, −43.9] | 358.2 | −45.0 [−45.6, −44.3] | −1.2 [−2.2, −0.2] |
| JVM | 16384 | 983.1 | 391.4 | −60.3 [−60.6, −59.9] | 379.0 | −61.6 [−62.0, −61.1] | −3.2 [−4.0, −2.4] |
| JVM | 32768 | 1,649.6 | 451.1 | −72.6 [−72.9, −72.3] | 411.0 | −75.1 [−75.2, −74.9] | −9.0 [−9.8, −8.2] |
| Native | 2 | 0.134 | 0.077 | −45.9 [−53.9, −36.4] | 0.058 | −59.1 [−66.0, −50.9] | −24.5 [−27.1, −21.8] |
| Native | 4 | 0.213 | 0.101 | −52.5 [−53.4, −51.5] | 0.060 | −71.9 [−72.9, −71.0] | −41.0 [−42.9, −39.0] |
| Native | 8 | 0.389 | 0.154 | −59.9 [−60.7, −59.1] | 0.070 | −81.6 [−82.1, −81.0] | −54.1 [−55.6, −52.6] |
| Native | 32 | 1.39 | 0.445 | −68.0 [−68.6, −67.3] | 0.119 | −91.2 [−91.8, −90.6] | −72.6 [−74.4, −70.7] |
| Native | 128 | 5.41 | 1.65 | −69.5 [−70.0, −69.0] | 0.316 | −94.2 [−94.3, −94.1] | −81.0 [−81.4, −80.7] |
| Native | 512 | 21.42 | 6.47 | −69.8 [−70.2, −69.5] | 1.09 | −94.9 [−95.0, −94.8] | −83.1 [−83.4, −82.9] |
| Native | 1024 | 42.50 | 12.39 | −70.8 [−71.1, −70.5] | 2.07 | −95.1 [−95.2, −95.0] | −83.2 [−83.5, −82.9] |
| Native | 2048 | 84.25 | 24.81 | −70.8 [−70.9, −70.7] | 4.11 | −95.2 [−95.2, −95.1] | −83.4 [−83.5, −83.3] |

## Reusing a shape

The first invocation includes preparing a new register plan. The second
store has private memory and empty plans, shares the decoded module
and runs after the first store's warm intervals. Each study compiler
reused exactly one shape from its 32-entry cache. Both columns exclude
installation, link and input setup. The platform library supplies static
functions and binds them per store. The study's expression cache belongs
to the benchmark.

| Host and mode | First ms | vs VM % [95% CI] | Second store µs | vs VM % [95% CI] |
|---|---:|---:|---:|---:|
| JVM `vm` | 24.65 | — | 779.7 | — |
| JVM `vector` | 38.00 | +55.2 [+50.7, +59.8] | 827.5 | +4.1 [−5.7, +14.9] |
| JVM `generated` | 41.36 | +70.4 [+66.5, +74.5] | 739.0 | −4.8 [−12.7, +3.7] |
| JVM `loop-kotlin` | 16.90 | −30.9 [−33.4, −28.2] | 836.9 | +7.9 [−1.4, +18.1] |
| JVM `loop-vector` | 36.08 | +47.3 [+44.1, +50.6] | 878.6 | +12.0 [+1.5, +23.6] |
| Native `vm` | 0.090 | — | 84.88 | — |
| Native `neon` | 0.089 | −1.1 [−6.2, +4.3] | 80.29 | −4.9 [−8.8, −0.8] |
| Native `generated` | 191.4 | +213527.7 [+203124.9, +224463.0] | 77.96 | −3.6 [−11.6, +5.1] |
| Native `loop-kotlin` | 0.066 | −25.6 [−28.6, −22.4] | 57.65 | −30.3 [−33.9, −26.6] |
| Native `loop-neon` | 0.054 | −39.0 [−42.4, −35.4] | 41.06 | −51.2 [−54.5, −47.7] |

## CLI

The [command comparison](../tools/cold-cli/compare.py) times process
launch through exit, including decode, linking, execution and output.
Each row used 16 fresh process pairs with the first arm alternating in
ABBA blocks. Every process printed `sum = 42` for `13 29` on the same
155,549-byte Kotlin/WASI module. Run each executable once first to
warm the file cache. An earlier pilot included a 247 ms first launch
of just one Native binary and was repeated in full.

Original is `db9bc2f`. VM is the updated default. Platform installs
the optional kernels on the updated runtime. The two comparisons ran
separately. Compare arms within a row.

| Host | Comparison | Elapsed ms | Change % [95% CI] | Peak RSS MiB | Change % [95% CI] |
|---|---|---:|---:|---:|---:|
| JVM | Original → VM | 199.46 → 277.54 | +20.4 [+5.4, +37.5] | 97.20 → 97.11 | −0.4 [−2.1, +1.3] |
| Native | Original → VM | 13.83 → 13.93 | +0.9 [−0.5, +2.3] | 18.84 → 19.00 | +0.8 [+0.7, +0.8] |
| JVM | VM → platform | 200.34 → 233.87 | +4.7 [−7.7, +18.7] | 103.56 → 101.58 | −0.9 [−2.6, +0.8] |
| Native | VM → platform | 14.02 → 14.01 | −0.8 [−2.8, +1.3] | 18.95 → 18.92 | −0.1 [−0.2, −0.1] |

The VM change added 40,592 bytes to the release Native CLI (6,258,312
to 6,298,904) and 65,082 bytes to the JVM core jar (1,182,195 to
1,247,277). Opting in added another 24,832 bytes to the Native command,
an 8,213-byte JVM vector jar and 78 bytes to the JVM launcher. The JDK
supplies the incubator module.

To reproduce the platform arm, build a second copy of the
[Native command](../../samples/wasi-cli) with `-Pkwasm.vector=true`
and a `nativeMain` dependency on `:vector`. Include the vector jar
in the second [JVM launcher's](../tools/cold-cli/ColdCli.kt) staged
`jvm/lib`. In both hosts opt in to `InternalKwasmApi` and call
`store.installPlatformVectorLoops()` before instantiation. Add
`--add-modules=jdk.incubator.vector` only to that JVM arm and allow its
single incubator warning in the output check. Neither JVM process
uses `-Xbatch` for the process comparison.

The [guest driver](workloads.py) separately timed the first `_start`
invocation with portable loops disabled and enabled. Both arms used
the same register binary and `-Xbatch` on JVM. No loop ran in a kernel.

| Host | VM ms | Loops ms | Change % [95% CI] |
|---|---:|---:|---:|
| JVM | 156.5 | 155.3 | +0.4 [−1.3, +2.1] |
| Native | 1.66 | 1.67 | +0.4 [−0.5, +1.3] |

## Guest coverage

The [guest driver](workloads.py) compares the register VM, portable
Kotlin loops and basic profiling using one binary per host. The JVM
uses `-Xbatch -Xms64m -Xmx512m` without the incubator module. This
differs from the [platform mixer](LOOPS.md#mixer) in classpath, heap,
warmup, driver and process order. Use the paired changes within each
experiment.

The first two counts cover the first guest invocation, excluding setup.
A separate stepped process checked them on each host. Register entries
and exits are cumulative through that invocation, including setup.
A shared count applies to both modes. For register counts an arrow
gives VM then loops. Every entry, exit and edge count matched across hosts.

Kernel share is wall time inside the instrumented Kotlin leaf divided by
the time of the warm batch, including host and VM overhead. For matching
loops each percentage is the median of 12 fresh `coverage` processes.
An arrow in the percentage columns gives the result after three warmup
batches then after 12, each batch making 4,096 calls. These clocks have
overhead, particularly for short loops. In all other cases the counter
recorded zero kernel entries. The CLI has only a cold invocation.

| Guest | Function entries | Taken backedges | Register entries | Register exits | JVM % in kernel | Native % in kernel |
|---|---:|---:|---:|---:|---:|---:|
| `audio-simd` | 1 | 2,047 | 1 | 0 | 35.4 → 33.8 | 88.7 → 88.8 |
| `sub-simd` | 1 | 2,047 | 1 | 0 | 35.3 → 33.6 | 88.4 → 88.5 |
| `mul-simd` | 1 | 2,047 | 1 | 0 | 36.2 → 34.7 | 88.4 → 88.6 |
| `copy-simd` | 1 | 2,047 | 1 | 0 | 22.7 → 21.6 | 80.9 → 81.2 |
| `fill-simd` | 1 | 2,047 | 1 | 0 | 21.7 → 20.8 | 80.4 → 80.8 |
| `c-mixer` | 1 | 1,023 | 1 | 0 | 0 | 0 |
| `audio` | 1 | 8,191 | 1 | 0 | 0 | 0 |
| `coremark` | 174,637 | 2,620,848 | 145,844 | 301 | 0 | 0 |
| `fuel` | 174,637 | 2,620,848 | 145,844 | 301 | 0 | 0 |
| `mixed` | 1 | 4,096 | 1 | 0 | 0 | 0 |
| `fib` | 2,692,537 | 0 | 1 | 0 | 0 | 0 |
| `compile` | 86,127 | 18,063 | 13,913 | 0 | 0 | 0 |
| `kotlin` | 500,311 | 30,269 | 69,446 | 0 | 0 | 0 |
| `layout` | 6 | 118 | 0 | 0 | 0 | 0 |
| `scroll` | 482 | 118 | 476 | 0 | 0 | 0 |
| `suspend` | 1 | 2,047 | 2 | 1 | 0 | 0 |
| `state` | 1 | 2,047 | 2 | 1 | 0 | 0 |
| `cli` | 2,631 | 589 | 344 | 0 | 0 | 0 |

All 2,048 iterations of each matching invocation ran in one kernel.
The five hand-written SIMD modules exercised all five eligible loops.
The [static scan](LOOPS.md#coverage) found none in the other modules,
including the C build of the same mixer. No time spent in the other
guests can be saved by this matcher.

## Warm guest timings

Values are µs per complete operation. Each process contributes the median
of five intervals after a cold invocation and three warmup intervals.
One interval contains 4,096 calls for SIMD and C mixers, 512 for scalar
audio, 2,048 for mixed arithmetic, 1,024 for UI and server cases, 16 for
compilation, eight for Fibonacci, two for linked Kotlin tests and one
100-iteration CoreMark run with or without fuel. Both changes use the
VM as reference. Only Profile enables counters.

| Workload | VM µs | Loop µs | Loop % [95% CI] | Profile µs | Profile % [95% CI] |
|---|---:|---:|---:|---:|---:|
| JVM `audio-simd` | 36.74 | 3.70 | −89.9 [−90.0, −89.7] | 42.47 | +15.9 [+14.8, +17.0] |
| JVM `sub-simd` | 36.34 | 3.77 | −89.7 [−89.8, −89.5] | 42.52 | +17.5 [+16.5, +18.6] |
| JVM `mul-simd` | 36.42 | 3.81 | −89.5 [−89.7, −89.4] | 43.70 | +20.4 [+19.0, +21.9] |
| JVM `copy-simd` | 23.07 | 2.23 | −90.3 [−90.4, −90.2] | 27.62 | +19.9 [+18.3, +21.6] |
| JVM `fill-simd` | 22.62 | 2.15 | −90.5 [−90.7, −90.3] | 24.43 | +7.1 [+6.2, +8.0] |
| JVM `c-mixer` | 45.01 | 45.28 | +0.4 [−0.6, +1.3] | 47.64 | +6.1 [+4.9, +7.2] |
| JVM `audio` | 115.0 | 115.9 | +1.1 [−0.6, +2.8] | 105.8 | −8.2 [−9.2, −7.1] |
| JVM `coremark` | 104,949 | 104,618 | −0.2 [−1.3, +0.9] | 107,472 | +2.6 [+1.6, +3.6] |
| JVM `fuel` | 111,559 | 111,323 | +0.2 [−0.5, +1.0] | 112,035 | +1.0 [−0.1, +2.2] |
| JVM `mixed` | 151.7 | 151.1 | −0.5 [−2.2, +1.2] | 153.8 | +1.4 [+0.3, +2.6] |
| JVM `fib` | 12,424 | 12,482 | +0.4 [−0.4, +1.2] | 13,212 | +6.0 [+5.3, +6.8] |
| JVM `compile` | 7,172 | 7,227 | +0.9 [−0.6, +2.3] | 7,308 | +2.6 [+1.2, +4.1] |
| JVM `kotlin` | 49,698 | 49,327 | −0.1 [−1.8, +1.6] | 52,584 | +5.9 [+4.2, +7.6] |
| JVM `layout` | 63.39 | 63.34 | −0.5 [−2.2, +1.2] | 71.69 | +12.8 [+11.4, +14.1] |
| JVM `scroll` | 112.2 | 111.4 | −0.9 [−2.5, +0.7] | 115.5 | +2.6 [+1.1, +4.1] |
| JVM `suspend` | 128.8 | 128.9 | −0.3 [−1.0, +0.5] | 134.3 | +4.0 [+2.0, +6.0] |
| JVM `state` | 153.1 | 153.3 | −0.1 [−1.9, +1.7] | 153.6 | +0.1 [−1.4, +1.6] |
| Native `audio-simd` | 40.74 | 10.51 | −74.2 [−74.4, −73.9] | 40.56 | −0.4 [−1.1, +0.4] |
| Native `sub-simd` | 41.28 | 10.30 | −74.9 [−75.1, −74.7] | 40.99 | −0.3 [−0.9, +0.3] |
| Native `mul-simd` | 40.68 | 10.33 | −74.5 [−74.8, −74.3] | 40.91 | +0.3 [−0.3, +1.0] |
| Native `copy-simd` | 30.92 | 5.66 | −81.6 [−81.8, −81.5] | 30.77 | −0.4 [−1.2, +0.3] |
| Native `fill-simd` | 30.39 | 5.41 | −82.1 [−82.3, −82.0] | 30.46 | +0.1 [−0.8, +1.1] |
| Native `c-mixer` | 41.41 | 41.34 | −0.4 [−1.4, +0.6] | 41.58 | +0.2 [−1.0, +1.3] |
| Native `audio` | 140.0 | 140.4 | −0.3 [−1.8, +1.3] | 143.1 | +2.2 [+0.8, +3.6] |
| Native `coremark` | 184,233 | 184,745 | +0.1 [−0.4, +0.5] | 186,961 | +1.7 [+1.2, +2.2] |
| Native `fuel` | 193,783 | 192,198 | −0.5 [−1.4, +0.3] | 193,810 | +0.6 [−0.2, +1.5] |
| Native `mixed` | 137.3 | 137.5 | −0.1 [−0.7, +0.6] | 136.9 | −0.3 [−0.9, +0.3] |
| Native `fib` | 23,295 | 23,382 | +0.3 [−0.9, +1.5] | 23,989 | +2.9 [+1.8, +3.9] |
| Native `compile` | 17,073 | 17,057 | 0.0 [−0.6, +0.6] | 17,349 | +1.5 [+0.6, +2.5] |
| Native `kotlin` | 116,326 | 116,504 | −0.1 [−1.0, +0.7] | 119,267 | +2.2 [+1.2, +3.2] |
| Native `layout` | 154.7 | 155.7 | +0.1 [−0.8, +1.0] | 155.0 | +0.3 [−0.7, +1.3] |
| Native `scroll` | 239.8 | 239.8 | 0.0 [−0.7, +0.7] | 242.0 | +1.3 [+0.3, +2.3] |
| Native `suspend` | 164.1 | 163.2 | −0.2 [−0.8, +0.5] | 163.5 | −0.1 [−0.9, +0.7] |
| Native `state` | 172.0 | 171.2 | −0.1 [−1.2, +1.0] | 172.2 | −0.1 [−1.0, +0.7] |

## Retired instructions

Billions of instructions per process from Darwin `proc_pid_rusage`.
The two differences use the same pairs as in the warm timings. These
totals also include process startup, cold work, warmups and checks.

| Workload | VM Ginst | Profile Ginst | Change % [95% CI] | Loop Ginst | Change % [95% CI] |
|---|---:|---:|---:|---:|---:|
| JVM `audio-simd` | 49.97 | 52.04 | +4.1 [+4.1, +4.1] | 11.26 | −77.5 [−77.5, −77.5] |
| JVM `sub-simd` | 50.11 | 52.17 | +4.1 [+4.1, +4.1] | 11.26 | −77.5 [−77.5, −77.5] |
| JVM `mul-simd` | 49.84 | 51.91 | +4.1 [+4.1, +4.1] | 11.40 | −77.1 [−77.1, −77.1] |
| JVM `copy-simd` | 35.06 | 36.24 | +3.4 [+3.4, +3.4] | 9.24 | −73.6 [−73.7, −73.6] |
| JVM `fill-simd` | 34.80 | 35.98 | +3.4 [+3.4, +3.4] | 8.94 | −74.3 [−74.3, −74.3] |
| JVM `c-mixer` | 55.15 | 56.67 | +2.7 [+2.7, +2.8] | 55.16 | 0.0 [0.0, 0.0] |
| JVM `audio` | 19.08 | 20.35 | +6.7 [+6.6, +6.7] | 19.10 | +0.1 [+0.1, +0.1] |
| JVM `coremark` | 40.50 | 41.16 | +1.6 [+1.6, +1.7] | 40.44 | −0.1 [−0.1, −0.1] |
| JVM `fuel` | 42.70 | 42.91 | +0.5 [+0.4, +0.5] | 42.65 | −0.1 [−0.2, 0.0] |
| JVM `mixed` | 88.45 | 88.40 | −0.1 [−0.1, −0.1] | 88.47 | 0.0 [0.0, 0.0] |
| JVM `fib` | 32.14 | 35.61 | +10.8 [+10.8, +10.8] | 32.14 | 0.0 [0.0, 0.0] |
| JVM `compile` | 61.02 | 61.39 | +0.6 [+0.5, +0.7] | 61.00 | 0.0 [−0.1, 0.0] |
| JVM `kotlin` | 59.03 | 60.51 | +2.5 [+2.4, +2.5] | 59.03 | 0.0 [−0.1, +0.1] |
| JVM `layout` | 43.06 | 43.78 | +1.7 [+1.6, +1.8] | 43.08 | 0.0 [0.0, +0.1] |
| JVM `scroll` | 53.02 | 53.54 | +1.0 [+0.9, +1.0] | 53.05 | 0.0 [0.0, +0.1] |
| JVM `suspend` | 38.48 | 38.95 | +1.2 [+1.2, +1.3] | 38.56 | +0.2 [+0.2, +0.3] |
| JVM `state` | 45.58 | 46.08 | +1.1 [+1.1, +1.1] | 45.67 | +0.2 [+0.2, +0.3] |
| Native `audio-simd` | 47.41 | 47.89 | +1.0 [+1.0, +1.0] | 13.06 | −72.5 [−72.5, −72.5] |
| Native `sub-simd` | 47.68 | 48.16 | +1.0 [+1.0, +1.0] | 12.53 | −73.7 [−73.7, −73.7] |
| Native `mul-simd` | 47.55 | 48.03 | +1.0 [+1.0, +1.0] | 12.80 | −73.1 [−73.1, −73.1] |
| Native `copy-simd` | 34.40 | 34.88 | +1.4 [+1.4, +1.4] | 6.29 | −81.7 [−81.7, −81.7] |
| Native `fill-simd` | 33.73 | 34.21 | +1.4 [+1.4, +1.4] | 5.29 | −84.3 [−84.3, −84.3] |
| Native `c-mixer` | 46.77 | 46.85 | +0.2 [+0.2, +0.2] | 46.77 | 0.0 [0.0, 0.0] |
| Native `audio` | 19.30 | 19.44 | +0.7 [+0.7, +0.7] | 19.30 | 0.0 [0.0, 0.0] |
| Native `coremark` | 43.61 | 44.07 | +1.1 [+1.1, +1.1] | 43.61 | 0.0 [0.0, 0.0] |
| Native `fuel` | 45.93 | 46.49 | +1.2 [+1.2, +1.2] | 45.93 | 0.0 [0.0, 0.0] |
| Native `mixed` | 79.11 | 79.32 | +0.3 [+0.3, +0.3] | 79.11 | 0.0 [0.0, 0.0] |
| Native `fib` | 41.26 | 42.66 | +3.4 [+3.4, +3.4] | 41.26 | 0.0 [0.0, 0.0] |
| Native `compile` | 52.65 | 52.95 | +0.6 [+0.6, +0.6] | 52.64 | 0.0 [0.0, 0.0] |
| Native `kotlin` | 48.97 | 49.73 | +1.6 [+1.5, +1.6] | 48.96 | 0.0 [0.0, 0.0] |
| Native `layout` | 34.11 | 34.28 | +0.5 [+0.4, +0.5] | 34.12 | 0.0 [0.0, +0.1] |
| Native `scroll` | 53.02 | 53.41 | +0.7 [+0.7, +0.8] | 53.02 | 0.0 [0.0, 0.0] |
| Native `suspend` | 31.36 | 31.46 | +0.3 [+0.3, +0.3] | 31.36 | 0.0 [0.0, 0.0] |
| Native `state` | 33.44 | 33.54 | +0.3 [+0.3, +0.3] | 33.45 | 0.0 [0.0, 0.0] |

## Compiler, UI and server phases

The [Kotlin/Wasm guest](../guest/src/wasmWasiMain/kotlin/Workloads.kt)
in `compile` composes and decodes WAT, plans a function, verifies its
stack maps and hashes its register code. This is a compiler workload
proxy. The `kotlin` case runs the linked Kotlin/WASI compatibility tests.
Both reuse a decoded module on a warm host. Create and link includes
the new store, instance and imports. First and repeat use that store.

The UI cases each issue 119 `place` imports per frame. First import
measures from guest invocation to the host callback. The frame time
above includes the full layout or scroll, through return to the host.

The server cases run out of fuel, capture a portable image, restore
into a new store with empty caches and run both copies to completion.
The `suspend` image was 364 bytes. The `state` image, captured before
a global write, was 372. Each was byte-identical across hosts and modes.
Park ends when a snapshot is safe. Restore excludes store creation.
Resume measures the first restored continuation with exactly the
remaining fuel. Capture and the original continuation are included in
the end-to-end warm timings only.

The phase measurements use separate processes to keep extra clocks
out of the throughput comparison. All times are in µs.

| Workload | Stage | VM µs | Loops µs | Change % [95% CI] |
|---|---:|---:|---:|---:|
| JVM `compile` | Create and link | 23,414 | 22,977 | −1.3 [−2.8, +0.2] |
| JVM `compile` | First | 123,068 | 123,380 | −0.3 [−2.7, +2.1] |
| JVM `compile` | Repeat | 7,152 | 7,241 | +0.4 [−2.1, +2.9] |
| JVM `kotlin` | Create and link | 28,724 | 28,693 | −0.9 [−3.4, +1.6] |
| JVM `kotlin` | First | 78,674 | 77,566 | −1.2 [−2.9, +0.5] |
| JVM `kotlin` | Repeat | 57,767 | 57,238 | −1.2 [−2.5, +0.2] |
| JVM `layout` | First import | 3.33 | 3.28 | +7.6 [−2.2, +18.4] |
| JVM `scroll` | First import | 3.62 | 3.66 | +6.0 [−1.7, +14.3] |
| JVM `suspend` | Park | 13.67 | 13.68 | −0.3 [−1.3, +0.7] |
| JVM `suspend` | Restore | 17.15 | 17.01 | −0.8 [−2.2, +0.5] |
| JVM `suspend` | Resume | 15.79 | 15.79 | −0.4 [−1.2, +0.5] |
| JVM `state` | Park | 17.83 | 17.69 | −0.1 [−0.9, +0.8] |
| JVM `state` | Restore | 20.80 | 20.62 | −1.7 [−3.6, +0.1] |
| JVM `state` | Resume | 18.74 | 20.10 | +6.8 [+5.9, +7.7] |
| Native `compile` | Create and link | 1,098 | 1,134 | +3.8 [−0.1, +7.8] |
| Native `compile` | First | 48,001 | 48,083 | +0.6 [−0.1, +1.2] |
| Native `compile` | Repeat | 17,108 | 17,131 | +0.4 [−0.7, +1.5] |
| Native `kotlin` | Create and link | 2,252 | 2,261 | −1.3 [−4.2, +1.6] |
| Native `kotlin` | First | 125,397 | 124,692 | 0.0 [−1.0, +0.9] |
| Native `kotlin` | Repeat | 118,313 | 116,678 | −0.8 [−2.0, +0.4] |
| Native `layout` | First import | 5.92 | 5.92 | −0.4 [−1.4, +0.7] |
| Native `scroll` | First import | 6.64 | 6.71 | +0.6 [0.0, +1.3] |
| Native `suspend` | Park | 60.98 | 60.94 | −0.4 [−1.3, +0.5] |
| Native `suspend` | Restore | 7.64 | 7.57 | −1.1 [−3.0, +0.8] |
| Native `suspend` | Resume | 19.95 | 19.72 | −0.3 [−2.0, +1.5] |
| Native `state` | Park | 64.28 | 64.33 | +0.9 [−1.6, +3.5] |
| Native `state` | Restore | 9.59 | 9.66 | +1.0 [−2.6, +4.8] |
| Native `state` | Resume | 22.74 | 22.73 | +0.8 [−2.0, +3.7] |

## Default VM versus the starting revision

Both arms leave profiling and kernels off. Original uses `db9bc2f`.
Current includes the optional-tier guards, direct register-bank
arithmetic for subtraction and multiplication, little-endian array view
handles on JDK 17 and typed byte-array access on Native. Android keeps
byte assembly. These are aggregate changes across revisions.

Fixed work and inputs match the [guest comparison](#warm-guest-timings).
Instruction counts cover the full process.

| Workload | Original µs | Current µs | Change % [95% CI] | Instructions % [95% CI] |
|---|---:|---:|---:|---:|
| JVM `audio-simd` | 44.78 | 36.74 | −18.0 [−18.7, −17.4] | −12.7 [−12.7, −12.7] |
| JVM `audio` | 120.4 | 115.0 | −4.8 [−6.2, −3.4] | −2.7 [−2.7, −2.6] |
| JVM `coremark` | 106,187 | 104,949 | −1.9 [−2.8, −0.9] | −1.8 [−1.8, −1.7] |
| JVM `fuel` | 109,262 | 111,559 | +1.7 [+1.0, +2.4] | +1.3 [+1.2, +1.3] |
| JVM `mixed` | 151.3 | 151.7 | +0.3 [−1.2, +1.9] | −2.0 [−2.0, −2.0] |
| JVM `compile` | 7,086 | 7,172 | +1.4 [−0.4, +3.2] | +0.2 [+0.1, +0.3] |
| JVM `kotlin` | 47,564 | 49,698 | +3.7 [+1.6, +5.9] | +0.3 [+0.3, +0.4] |
| JVM `layout` | 66.00 | 63.39 | −3.5 [−4.5, −2.6] | +0.3 [+0.2, +0.3] |
| JVM `scroll` | 111.4 | 112.2 | +1.1 [−0.2, +2.4] | +0.8 [+0.8, +0.9] |
| JVM `suspend` | 128.9 | 128.8 | −0.6 [−2.7, +1.5] | +1.6 [+1.6, +1.7] |
| JVM `state` | 169.7 | 153.1 | −10.0 [−11.3, −8.6] | −3.5 [−3.5, −3.4] |
| Native `audio-simd` | 46.28 | 40.74 | −11.8 [−12.4, −11.3] | −14.8 [−14.8, −14.8] |
| Native `audio` | 145.6 | 140.0 | −3.6 [−4.5, −2.7] | −6.3 [−6.4, −6.3] |
| Native `coremark` | 184,480 | 184,233 | −0.4 [−1.0, +0.3] | −0.8 [−0.8, −0.8] |
| Native `fuel` | 191,161 | 193,783 | +0.8 [0.0, +1.6] | 0.0 [0.0, 0.0] |
| Native `mixed` | 146.0 | 137.3 | −5.8 [−6.6, −4.9] | −6.7 [−6.7, −6.7] |
| Native `compile` | 17,071 | 17,073 | +0.1 [−0.8, +0.9] | +0.2 [+0.2, +0.2] |
| Native `kotlin` | 115,689 | 116,326 | +0.7 [−0.2, +1.6] | +0.3 [+0.3, +0.3] |
| Native `layout` | 153.8 | 154.7 | +0.6 [−0.2, +1.4] | 0.0 [0.0, +0.1] |
| Native `scroll` | 238.9 | 239.8 | +0.4 [−0.4, +1.2] | +0.5 [+0.5, +0.5] |
| Native `suspend` | 160.2 | 164.1 | +1.9 [+1.2, +2.6] | +0.8 [+0.8, +0.8] |
| Native `state` | 173.5 | 172.0 | −0.2 [−1.3, +1.0] | −0.9 [−0.9, −0.9] |

## Main regression checks

The [regression driver](../tools/regression_pairs.py) repeats the
[main comparison](../EXECUTION.md#main-regression-checks) on both builds
with profiling and kernels off. Eight process pairs per case and host
run two ABBA blocks. Each process uses three warmups and five measured
500 ms intervals. JMH uses `-Xbatch -Xmx1g`. Native uses the release
executable with GC between intervals. Each arm reports the median of
the eight process means. The time limit fixes interval length, so the
number of operations can vary.

| Workload | JVM µs before → after | Change % [95% CI] | Native µs before → after | Change % [95% CI] |
|---|---:|---:|---:|---:|
| fib35 | 140,970 → 140,806 | −0.2 [−1.4, +1.0] | 256,026 → 258,786 | −0.1 [−1.8, +1.6] |
| fib35CheckpointCompiledOutEquivalent | 128,589 → 130,411 | +1.3 [−0.1, +2.6] | 258,597 → 252,794 | −2.1 [−5.1, +1.0] |
| sha256Loop | 216.3 → 215.6 | −0.4 [−1.3, +0.5] | 266.6 → 269.0 | +0.6 [−0.3, +1.5] |
| sha256LoopCheckpointCompiledOutEquivalent | 217.3 → 217.0 | 0.0 [−0.7, +0.7] | 268.0 → 268.5 | −0.1 [−0.9, +0.8] |
| jsonParse | 5.19 → 5.18 | −0.3 [−2.2, +1.7] | 6.69 → 6.73 | +0.3 [−0.4, +1.0] |
| jsonParseCheckpointCompiledOutEquivalent | 5.27 → 5.23 | +0.4 [−1.5, +2.3] | 6.65 → 6.71 | +0.7 [0.0, +1.3] |
| hostToGuestPlain | 0.29 → 0.29 | +0.5 [−0.7, +1.7] | 1.23 → 1.24 | +1.3 [+0.6, +2.1] |
| hostToGuestPlainCheckpointCompiledOutEquivalent | 0.28 → 0.28 | +1.2 [−0.4, +2.8] | 1.22 → 1.24 | +1.4 [+0.7, +2.0] |
| guestToHostPlainRoundtrip | 0.36 → 0.36 | +0.7 [−1.0, +2.5] | 1.56 → 1.58 | +0.9 [+0.2, +1.6] |
| guestToHostSuspendRoundtrip | 0.44 → 0.44 | +0.6 [−0.9, +2.1] | 1.79 → 1.80 | +0.7 [−0.1, +1.4] |
| decodeValidateInstantiate5MiB | 73.49 → 71.97 | +1.6 [−9.8, +14.6] | 321.2 → 330.9 | +2.8 [−0.5, +6.3] |
| encode64MiB | 1,587 → 1,612 | +0.4 [−1.8, +2.7] | 4,404 → 4,437 | +0.3 [−1.3, +2.0] |
| restore64MiB | 1,659 → 1,649 | −0.6 [−3.2, +2.0] | 4,568 → 4,509 | −0.8 [−2.1, +0.6] |
| localTransfer | 18.71 → 18.69 | 0.0 [−0.7, +0.7] | 29.00 → 28.30 | −2.3 [−2.6, −2.0] |
| firstInvoke | 2.81 → 2.77 | −1.4 [−2.5, −0.3] | 7.22 → 7.21 | −0.1 [−1.4, +1.2] |

## Sensitivity checks

Eight fresh pairs repeated each non-CLI comparison where the largest
VM time or largest paired ratio to the VM exceeded 1.5 times its
smallest value within an arm. This covers host load changes affecting
both arms. We also repeated cases whose original interval showed a
slowdown for the updated VM or for portable loops. Selection uses
unrounded values. The workloads and interval lengths remained unchanged.
These repeats were selected after the first experiment.
They do not replace any rows above.

| Workload | VM µs | VM vs original % [95% CI] | Loop vs VM % [95% CI] | Profile vs VM % [95% CI] |
|---|---:|---:|---:|---:|
| JVM `fuel` | 112,224 | +1.0 [0.0, +2.1] | +1.0 [−0.6, +2.6] | +0.9 [−1.2, +3.2] |
| Native `fuel` | 192,193 | −0.6 [−1.3, +0.1] | 0.0 [−0.8, +0.7] | +2.1 [+1.4, +2.8] |
| JVM `kotlin` | 49,113 | +2.5 [+1.3, +3.6] | −0.4 [−1.8, +1.0] | +6.3 [+5.3, +7.2] |
| Native `suspend` | 162.7 | +2.3 [+0.7, +4.0] | −0.3 [−1.7, +1.1] | −0.8 [−1.9, +0.4] |

### Longer JVM warmup

To check the effect of compilation during the measured intervals,
every non-CLI JVM workload ran again with 12 warmup and
nine timed intervals in eight new pairs. Work per interval stayed
the same. Instruction counts cover each full process. A dash means
the original driver lacked that case.

| JVM guest | VM µs | VM vs original % [95% CI] | Loops µs | vs VM % [95% CI] | Profile µs | vs VM % [95% CI] | Profile instructions vs VM % [95% CI] |
|---|---:|---:|---:|---:|---:|---:|---:|
| `audio-simd` | 36.54 | −17.8 [−18.6, −17.0] | 3.37 | −90.7 [−90.8, −90.7] | 42.31 | +15.8 [+15.0, +16.7] | +4.5 [+4.4, +4.5] |
| `sub-simd` | 36.17 | — | 3.39 | −90.6 [−90.7, −90.5] | 42.73 | +18.2 [+17.0, +19.5] | +4.4 [+4.4, +4.4] |
| `mul-simd` | 35.94 | — | 3.55 | −90.1 [−90.3, −89.9] | 43.36 | +20.8 [+18.9, +22.7] | +4.5 [+4.5, +4.5] |
| `copy-simd` | 22.57 | — | 1.96 | −91.3 [−91.5, −91.1] | 27.21 | +20.4 [+19.1, +21.8] | +3.6 [+3.6, +3.6] |
| `fill-simd` | 22.48 | — | 1.87 | −91.7 [−91.9, −91.5] | 24.00 | +6.8 [+5.2, +8.4] | +3.6 [+3.6, +3.7] |
| `c-mixer` | 44.69 | — | 44.61 | −0.3 [−1.2, +0.7] | 47.40 | +6.3 [+5.0, +7.6] | +2.9 [+2.9, +2.9] |
| `audio` | 108.9 | −5.0 [−6.0, −4.0] | 108.6 | 0.0 [−1.5, +1.4] | 98.18 | −9.6 [−11.2, −7.9] | +7.6 [+7.6, +7.6] |
| `coremark` | 105,345 | −1.6 [−3.0, −0.2] | 104,548 | −0.3 [−1.4, +0.8] | 107,566 | +2.4 [+1.4, +3.5] | +1.2 [+1.2, +1.3] |
| `fuel` | 111,323 | +1.1 [−0.3, +2.5] | 111,196 | 0.0 [−1.1, +1.0] | 113,120 | +1.4 [+0.1, +2.7] | +0.5 [+0.4, +0.6] |
| `mixed` | 150.1 | −0.5 [−1.7, +0.6] | 150.6 | +0.3 [−1.0, +1.5] | 153.2 | +2.2 [+1.0, +3.4] | −0.1 [−0.1, −0.1] |
| `fib` | 12,479 | — | 12,430 | −0.2 [−1.6, +1.2] | 13,022 | +4.8 [+3.6, +6.0] | +11.3 [+11.3, +11.3] |
| `compile` | 6,983 | +1.4 [+0.6, +2.1] | 7,024 | +0.3 [−1.1, +1.7] | 7,006 | +0.5 [−0.9, +1.8] | +0.5 [+0.4, +0.6] |
| `kotlin` | 48,177 | +1.5 [+0.3, +2.7] | 47,634 | −0.5 [−2.1, +1.1] | 51,658 | +7.4 [+6.5, +8.3] | +2.6 [+2.4, +2.8] |
| `layout` | 61.55 | −3.6 [−5.6, −1.6] | 61.58 | +0.1 [−2.0, +2.3] | 70.55 | +14.6 [+13.5, +15.7] | +1.7 [+1.5, +1.8] |
| `scroll` | 110.1 | +0.1 [−1.2, +1.5] | 110.5 | +1.2 [−2.0, +4.4] | 112.7 | +2.6 [+1.1, +4.1] | +0.6 [+0.5, +0.7] |
| `suspend` | 36.41 | +4.4 [+3.4, +5.4] | 36.45 | −0.1 [−0.9, +0.7] | 40.37 | +11.1 [+9.5, +12.8] | +1.3 [+1.3, +1.4] |
| `state` | 44.62 | −27.2 [−28.7, −25.7] | 44.52 | +1.4 [−2.9, +6.0] | 45.62 | +2.1 [+0.4, +3.9] | +0.9 [+0.9, +0.9] |

### Main regression repeats

The same criteria applied to the main regression checks. Each selected
case ran with eight new pairs under the original protocol.

| Workload | Original µs | Updated µs | Change % [95% CI] |
|---|---:|---:|---:|
| Native hostToGuestPlain | 1.23 | 1.23 | +0.3 [−0.3, +0.9] |
| Native hostToGuestPlainCheckpointCompiledOutEquivalent | 1.21 | 1.22 | +0.8 [+0.1, +1.4] |
| Native guestToHostPlainRoundtrip | 1.55 | 1.56 | −0.1 [−1.2, +1.0] |
| JVM decodeValidateInstantiate5MiB | 70.84 | 70.82 | +2.4 [−4.7, +10.0] |

## Repeated startup measurements

Process times varied substantially during the first CLI comparison.
A second session repeated both command comparisons from the
[CLI section](#cli) with 16 fresh pairs, using the same staged binaries
and inputs. Baseline and platform processes again alternated order.

| Host | Comparison | Elapsed ms | Change % [95% CI] | Peak RSS MiB | Change % [95% CI] |
|---|---|---:|---:|---:|---:|
| JVM | Original → VM | 255.38 → 249.75 | −2.5 [−9.4, +4.9] | 108.04 → 106.89 | −1.5 [−4.0, +1.1] |
| Native | Original → VM | 13.10 → 13.23 | +1.1 [−0.4, +2.5] | 18.85 → 18.98 | +0.8 [+0.7, +0.8] |
| JVM | VM → platform | 199.83 → 270.20 | +22.0 [+10.0, +35.3] | 106.33 → 106.76 | −0.5 [−3.0, +2.1] |
| Native | VM → platform | 12.68 → 12.64 | −1.2 [−3.1, +0.7] | 18.95 → 18.92 | −0.1 [−0.2, −0.1] |

JVM elapsed times clustered around 200 and 290 ms in the first
comparison. A further check ran 192 triplets per host. Each triplet
launched the original VM, the updated VM and the platform build in
separate processes. Each of 16 blocks used all six orders twice.
Each build ran once first to warm the file cache. The table shows
medians over all launches and paired intervals computed from the 16
block means of log ratios. CPU includes user and system time across
threads. Both comparisons use the same updated VM observations.

| Host | Comparison | Elapsed ms | Change % [95% CI] | CPU ms | Change % [95% CI] | Peak RSS MiB | Change % [95% CI] |
|---|---|---:|---:|---:|---:|---:|---:|
| Native | Original → VM | 12.77 → 12.84 | +0.1 [−0.3, +0.5] | 11.12 → 11.20 | +0.3 [−0.1, +0.7] | 18.80 → 18.95 | +0.8 [+0.8, +0.8] |
| Native | VM → Platform | 12.84 → 12.79 | −0.2 [−0.6, +0.2] | 11.20 → 11.19 | 0.0 [−0.3, +0.2] | 18.95 → 18.92 | −0.1 [−0.2, −0.1] |
| JVM | Original → VM | 211.60 → 209.76 | −0.6 [−3.3, +2.3] | 520.59 → 528.29 | +1.5 [+0.5, +2.5] | 103.15 → 103.52 | +0.6 [−0.1, +1.3] |
| JVM | VM → Platform | 209.76 → 255.39 | +9.3 [+4.8, +13.9] | 528.29 → 525.53 | +1.4 [+0.2, +2.6] | 103.52 → 104.05 | +0.8 [−0.4, +2.1] |

A separate JVM follow-up used all 24 orders of four commands in each
of 16 blocks. The intervals again use block means of paired log ratios.
VM runs the updated launcher without platform support. Flag adds
`--add-modules=jdk.incubator.vector` to that command. Jar also adds
the vector jar, keeping the launcher unchanged. Platform uses the same
classpath with the launcher that installs the compiler. Every command
checks the same output. There are 384 launches of each configuration.

| Host | Comparison | Elapsed ms | Change % [95% CI] | CPU ms | Change % [95% CI] | Peak RSS MiB | Change % [95% CI] |
|---|---|---:|---:|---:|---:|---:|---:|
| JVM | VM → Flag | 210.88 → 215.23 | +1.0 [−1.7, +3.7] | 586.16 → 583.43 | +0.1 [−0.5, +0.7] | 106.09 → 105.11 | −0.3 [−1.2, +0.6] |
| JVM | Flag → Jar | 215.23 → 218.60 | +3.7 [+1.8, +5.6] | 583.43 → 570.87 | −1.1 [−2.0, −0.2] | 105.11 → 103.83 | −0.1 [−1.3, +1.2] |
| JVM | Jar → Platform | 218.60 → 255.81 | +7.3 [+4.4, +10.3] | 570.87 → 581.22 | +1.1 [+0.3, +2.0] | 103.83 → 103.36 | −0.2 [−0.9, +0.5] |
| JVM | VM → Platform | 210.88 → 255.81 | +12.3 [+8.9, +15.9] | 586.16 → 581.22 | +0.1 [−0.4, +0.6] | 106.09 → 103.36 | −0.6 [−1.2, +0.1] |

The guest driver also repeated the first `_start` call in 12 new pairs.

| Host | VM ms | Loops ms | Change % [95% CI] |
|---|---:|---:|---:|
| JVM | 154.5 | 156.1 | +2.0 [−0.3, +4.3] |
| Native | 1.68 | 1.68 | −0.2 [−1.2, +0.7] |

Every mixer startup series also ran again in 12 new pairs.
Two longer JVM series tested reuse past 32,768 calls.

| Host | Calls | VM ms | Kotlin ms | vs VM % [95% CI] | SIMD ms | vs VM % [95% CI] | SIMD vs Kotlin % [95% CI] |
|---|---:|---:|---:|---:|---:|---:|---:|
| JVM | 2 | 24.37 | 18.05 | −23.2 [−25.6, −20.8] | 42.59 | +78.8 [+73.9, +83.8] | +132.9 [+123.9, +142.3] |
| JVM | 4 | 25.52 | 20.04 | −20.5 [−23.5, −17.5] | 51.19 | +102.8 [+97.1, +108.7] | +155.3 [+145.3, +165.7] |
| JVM | 8 | 37.37 | 23.01 | −38.1 [−39.6, −36.5] | 54.93 | +47.5 [+43.4, +51.7] | +138.2 [+128.8, +147.9] |
| JVM | 32 | 54.82 | 45.46 | −15.1 [−17.7, −12.5] | 58.49 | +8.4 [+6.0, +10.8] | +27.7 [+23.6, +31.9] |
| JVM | 128 | 74.15 | 71.91 | −3.3 [−4.7, −1.8] | 78.31 | +5.8 [+3.0, +8.8] | +9.4 [+7.5, +11.3] |
| JVM | 512 | 127.4 | 117.2 | −7.0 [−8.7, −5.3] | 124.3 | −2.2 [−3.4, −1.0] | +5.2 [+3.1, +7.3] |
| JVM | 1024 | 152.6 | 123.8 | −19.0 [−20.9, −17.0] | 127.8 | −15.7 [−17.4, −14.0] | +4.0 [+1.6, +6.5] |
| JVM | 2048 | 203.4 | 136.2 | −33.2 [−34.7, −31.8] | 140.1 | −31.9 [−33.0, −30.8] | +2.0 [+0.5, +3.5] |
| JVM | 4096 | 390.7 | 252.2 | −35.6 [−36.7, −34.4] | 252.8 | −35.5 [−36.8, −34.2] | +0.1 [−2.2, +2.4] |
| JVM | 8192 | 650.3 | 360.8 | −44.0 [−45.3, −42.6] | 356.8 | −45.1 [−45.8, −44.4] | −2.0 [−3.5, −0.5] |
| JVM | 16384 | 985.2 | 389.0 | −60.2 [−60.8, −59.6] | 375.1 | −61.9 [−62.3, −61.6] | −4.3 [−5.6, −3.0] |
| JVM | 32768 | 1,660.2 | 449.3 | −72.8 [−73.0, −72.6] | 416.8 | −74.9 [−75.2, −74.5] | −7.6 [−8.9, −6.2] |
| JVM | 65536 | 2,983.4 | 571.5 | −80.9 [−81.0, −80.8] | 489.2 | −83.6 [−83.8, −83.5] | −14.4 [−15.1, −13.5] |
| JVM | 131072 | 5,660.4 | 804.8 | −85.7 [−85.8, −85.7] | 624.6 | −88.9 [−89.0, −88.9] | −22.3 [−23.0, −21.6] |
| Native | 2 | 0.123 | 0.075 | −45.1 [−55.5, −32.1] | 0.055 | −58.8 [−66.4, −49.5] | −25.0 [−28.4, −21.4] |
| Native | 4 | 0.221 | 0.104 | −53.3 [−54.8, −51.8] | 0.068 | −69.9 [−71.4, −68.5] | −35.6 [−37.8, −33.3] |
| Native | 8 | 0.383 | 0.156 | −60.2 [−62.7, −57.6] | 0.068 | −81.2 [−82.5, −79.8] | −52.7 [−55.4, −49.7] |
| Native | 32 | 1.38 | 0.441 | −68.3 [−68.9, −67.5] | 0.115 | −91.7 [−92.0, −91.4] | −73.8 [−74.6, −73.1] |
| Native | 128 | 5.35 | 1.63 | −69.6 [−69.8, −69.4] | 0.305 | −94.3 [−94.3, −94.2] | −81.2 [−81.4, −80.9] |
| Native | 512 | 21.04 | 6.33 | −69.7 [−70.3, −69.1] | 1.04 | −95.1 [−95.1, −95.0] | −83.7 [−84.1, −83.4] |
| Native | 1024 | 42.07 | 12.24 | −70.9 [−71.0, −70.8] | 2.04 | −95.2 [−95.2, −95.1] | −83.4 [−83.6, −83.3] |
| Native | 2048 | 84.24 | 24.47 | −71.0 [−71.1, −70.8] | 4.07 | −95.2 [−95.2, −95.1] | −83.4 [−83.5, −83.3] |

## Repeated phase timings

All [six workloads](#compiler-ui-and-server-phases) ran again in 12
fresh pairs per host with the same warmup and inputs. Times are in µs.

| Workload | Stage | VM µs | Loops µs | Change % [95% CI] |
|---|---:|---:|---:|---:|
| JVM `compile` | Create and link | 22,867 | 22,840 | −0.4 [−2.1, +1.4] |
| JVM `compile` | First | 121,571 | 121,549 | +0.2 [−1.6, +2.0] |
| JVM `compile` | Repeat | 7,128 | 7,194 | +1.4 [−2.0, +4.9] |
| JVM `kotlin` | Create and link | 28,435 | 28,716 | +1.0 [−0.2, +2.2] |
| JVM `kotlin` | First | 77,126 | 78,806 | +1.7 [+0.1, +3.3] |
| JVM `kotlin` | Repeat | 56,857 | 57,446 | +1.3 [−0.6, +3.3] |
| JVM `layout` | First import | 3.39 | 3.24 | −3.6 [−5.0, −2.2] |
| JVM `scroll` | First import | 3.63 | 3.62 | −0.1 [−3.0, +2.9] |
| JVM `suspend` | Park | 13.69 | 13.59 | −0.8 [−3.4, +1.8] |
| JVM `suspend` | Restore | 16.99 | 17.24 | +0.5 [−3.1, +4.3] |
| JVM `suspend` | Resume | 15.72 | 15.75 | +0.1 [−1.5, +1.6] |
| JVM `state` | Park | 17.74 | 17.69 | +0.2 [−1.9, +2.4] |
| JVM `state` | Restore | 22.27 | 22.46 | +1.3 [−1.2, +3.8] |
| JVM `state` | Resume | 18.75 | 18.73 | +0.6 [−1.9, +3.1] |
| Native `compile` | Create and link | 1,124 | 1,128 | −1.0 [−6.7, +4.9] |
| Native `compile` | First | 48,248 | 48,189 | −0.2 [−2.3, +1.9] |
| Native `compile` | Repeat | 17,311 | 17,167 | −0.6 [−2.6, +1.6] |
| Native `kotlin` | Create and link | 2,247 | 2,230 | 0.0 [−1.6, +1.5] |
| Native `kotlin` | First | 124,223 | 124,254 | 0.0 [−0.6, +0.7] |
| Native `kotlin` | Repeat | 115,683 | 116,104 | +0.1 [−1.0, +1.3] |
| Native `layout` | First import | 5.94 | 5.88 | −0.4 [−1.6, +0.7] |
| Native `scroll` | First import | 6.64 | 6.67 | +0.8 [−0.5, +2.1] |
| Native `suspend` | Park | 60.78 | 61.37 | +0.8 [−0.2, +1.8] |
| Native `suspend` | Restore | 7.61 | 7.67 | +1.4 [−0.9, +3.8] |
| Native `suspend` | Resume | 19.77 | 20.04 | +1.9 [+0.3, +3.5] |
| Native `state` | Park | 64.59 | 64.43 | 0.0 [−0.7, +0.8] |
| Native `state` | Restore | 9.65 | 9.64 | −0.4 [−2.0, +1.1] |
| Native `state` | Resume | 22.93 | 22.91 | +0.4 [−0.5, +1.3] |

## Isolating JVM recovery costs

The benchmark driver changed between revisions. To isolate the
runtime, run the original driver classes against each staged `jvm/lib`
directory. Only the core jar differs among the 51 jars. A denotes
`db9bc2f`, B the updated revision. Each pair of letters identifies
the driver then the runtime. Both leave profiling and kernels off.
Core compares A/B against A/A. Driver compares B/B against A/B.

Each row uses 12 new process triples with the same work per interval
as in the [guest comparison](#warm-guest-timings). Three warmups
precede five samples, or 12 precede nine. The longer comparison also
includes any other cases where the [longer JVM warmup](#longer-jvm-warmup)
showed a slowdown versus the original VM. The last column compares
retired instructions across the full process with the original driver.

| Guest | Warmups | A/A µs | A/B µs | Core % [95% CI] | B/B µs | Driver % [95% CI] | Core instructions % [95% CI] |
|---|---:|---:|---:|---:|---:|---:|---:|
| suspend | 3 | 128.53 | 128.77 | −0.3 [−1.1, +0.6] | 128.96 | +0.3 [−0.6, +1.2] | −0.4 [−0.5, −0.4] |
| suspend | 12 | 35.11 | 36.38 | +3.2 [+2.0, +4.5] | 36.19 | −0.3 [−1.9, +1.4] | −0.6 [−0.6, −0.5] |
| state | 3 | 169.82 | 151.99 | −9.8 [−11.1, −8.6] | 151.11 | −0.6 [−2.2, +0.9] | −5.0 [−5.1, −5.0] |
| state | 12 | 60.64 | 44.06 | −27.3 [−28.0, −26.5] | 44.22 | +0.5 [−0.7, +1.8] | −8.5 [−8.6, −8.5] |
| compile | 12 | 6798.42 | 6874.47 | +1.3 [+0.5, +2.1] | 6871.05 | −0.4 [−1.3, +0.5] | +0.3 [+0.3, +0.4] |
| kotlin | 12 | 47681.42 | 48236.59 | +1.5 [−0.1, +3.1] | 48418.55 | −0.2 [−1.4, +1.1] | +0.4 [+0.2, +0.7] |

An independent JVM probe compiled once against the original core
timed the same steps on each runtime. Each case used another 12 pairs
per warmup length. The probe checked the first snapshot against the
stepped run and verified results and fuel on every round trip.
Capture includes checking the parked state. Create and restore includes
constructing the target store. Each continuation includes its fuel
refill. Total also includes cancellation and coroutine overhead.
Columns are medians, so phase times need not add to the total.

| Guest | Warmups | Phase | Original µs | Updated µs | Change % [95% CI] |
|---|---:|---:|---:|---:|---:|
| suspend | 3 | Park | 6.98 | 7.16 | +1.6 [−1.2, +4.5] |
| suspend | 3 | Capture | 61.50 | 61.22 | +0.5 [−0.9, +2.0] |
| suspend | 3 | Create and restore | 7.84 | 7.97 | 0.0 [−6.1, +6.5] |
| suspend | 3 | Resume restored | 13.09 | 14.09 | +7.9 [+5.6, +10.2] |
| suspend | 3 | Finish original | 13.14 | 12.93 | −1.1 [−2.2, 0.0] |
| suspend | 3 | Total | 127.80 | 128.62 | +1.2 [−0.3, +2.8] |
| suspend | 12 | Park | 6.36 | 6.56 | +3.2 [+2.1, +4.3] |
| suspend | 12 | Capture | 0.64 | 0.65 | +1.9 [−3.1, +7.2] |
| suspend | 12 | Create and restore | 1.93 | 1.88 | −1.9 [−4.8, +1.1] |
| suspend | 12 | Resume restored | 12.19 | 12.64 | +3.7 [+2.3, +5.0] |
| suspend | 12 | Finish original | 11.95 | 12.39 | +3.4 [+2.3, +4.6] |
| suspend | 12 | Total | 34.78 | 35.76 | +2.8 [+1.5, +4.1] |
| state | 3 | Park | 14.87 | 10.58 | −29.2 [−30.2, −28.2] |
| state | 3 | Capture | 73.30 | 72.96 | −0.4 [−2.5, +1.7] |
| state | 3 | Create and restore | 10.39 | 11.57 | +10.1 [+6.2, +14.1] |
| state | 3 | Resume restored | 23.33 | 16.65 | −29.0 [−30.4, −27.5] |
| state | 3 | Finish original | 21.30 | 14.67 | −31.0 [−32.1, −29.9] |
| state | 3 | Total | 169.97 | 152.21 | −10.1 [−11.7, −8.4] |
| state | 12 | Park | 14.27 | 9.96 | −30.2 [−31.1, −29.3] |
| state | 12 | Capture | 0.74 | 0.70 | −3.7 [−7.6, +0.4] |
| state | 12 | Create and restore | 2.41 | 3.27 | +36.1 [+29.3, +43.2] |
| state | 12 | Resume restored | 21.01 | 14.89 | −29.1 [−30.0, −28.3] |
| state | 12 | Finish original | 19.99 | 13.99 | −30.0 [−30.7, −29.3] |
| state | 12 | Total | 60.05 | 43.70 | −27.2 [−28.1, −26.2] |
