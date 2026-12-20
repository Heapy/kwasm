# Cost of the Core 3.0 changes

The main comparison uses register schedule C in two revisions.
[24e6ae0](https://github.com/Heapy/kwasm/commit/24e6ae0) predates SIMD.
[51b30ae](https://github.com/Heapy/kwasm/commit/51b30aed4ef95d84e87b97a3f93712b5b4f7e16a)
includes both SIMD families, portable snapshots with vectors, sparse Memory64
and custom section sharing. The [platform kernels](vector-study/) are off.
This comparison includes all changes through `51b30ae`. [Separate experiments](SIMD.md)
isolate stack storage and load fusion. The [follow-up](#recursive-dispatch-follow-up)
tests the recursive dispatch change at [2ff628d](https://github.com/Heapy/kwasm/commit/2ff628d14c79a18931e0f525fecc89a4392d8d88)
on Fibonacci, CoreMark and the compiler workload. The subsequent
[Relaxed SIMD correction](https://github.com/Heapy/kwasm/commit/3cfa35ca957389023135fe51eb455feddb46fca4)
touches two dot-product operations unused by these guests.
The [decoder and validator follow-up](#decoder-and-validator-follow-up)
isolates the startup change at [9c91a44](https://github.com/Heapy/kwasm/commit/9c91a44f11de20cbad50bcb572d9910209cacaef).
The [final comparison](#final-comparison-with-the-pre-simd-revision) pairs
`9c91a44` directly with `24e6ae0` for cold CLI, compiler and CoreMark.
Binary sizes below refer to the measured builds.

- On identical stereo input, the fused SIMD guest reduced warm time by 65.4%
  on JVM and 66.7% on Native relative to the scalar guest. The loop performs
  one quarter as many iterations. The [12-pair comparison](SIMD.md#register-vm-and-load-fusion)
  also found a first-call cost for JVM fusion.
- In the main comparison, all 18 warm intervals for the nine scalar
  workloads include zero. Register plans, entry and exit counts, results
  and guest heap counters agree. The wide intervals still allow material
  slowdowns. Neither host showed a clear change in cold CLI time in that run.
- At `51b30ae` JVM compiler setup took 11.3% longer [0.5, 23.3]. Peak RSS on JVM
  rose about 2% for suspension and the mixed loop. Native suspension setup
  fell 33.7% [9.6, 51.4] and the first call of the mixed loop rose 9.2%
  [0.4, 18.7]. These exploratory intervals are unadjusted for the number
  of comparisons. The [main checks](#main-regression-checks) also found
  an unstable JVM Fibonacci control.
- Splitting the recursive dispatcher reduced the control's JVM time by
  50.7% [25.1, 67.6]. Splitting the
  decoder and validator reduced JVM cold process CPU time by 8.7%
  [5.4, 11.9] for the compiler guest and 3.3% [1.6, 5.0] for Kotlin/WASI.
  These last two estimates compare adjacent runtime builds.
- Against `24e6ae0` the final repeat found a 6.3% [2.3, 10.2] reduction
  in JVM cold CLI time. The Native estimate was +14.2% [−13.2, +50.2].
  The earlier JVM compiler setup regression did not recur. Warm CoreMark
  and compiler results remain inconclusive on both hosts.

## Scalar guests

Both builds use the same bytes. The older build allows inert vector
declarations for the Kotlin guests. The harness compares each guest with
a single-stepped run on both targets and checks every call's result.

| Guest | Work per call | Calls per warm interval JVM / Native |
|---|---|---:|
| coremark | Fixed 100-iteration [CoreMark](upstreams.lock.json) | 2 / 1 |
| fuel | Same run with unit fuel metering | 1 / 1 |
| kotlin | Run the compiled Kotlin/WASI bindgen tests and check their output | 4 / 3 |
| compile | Invoke a Kotlin/Wasm [compiler plugin workload](guest/src/wasmWasiMain/kotlin/Workloads.kt) which assembles WAT, decodes, validates, builds SSA, lowers and checks a register plan | 23 / 10 |
| layout | Place 119 visible rectangles via host imports and check a geometry hash | 2,459 / 1,349 |
| scroll | Same imports with 75% interpolation | 1,734 / 666 |
| suspend | Park a 2,048-iteration loop on fuel, serialize, restore into a fresh store and resume both copies | 320 / 1,398 |
| state | Same round trip with a mutable i64 global, checking state before and after resumption | 279 / 1,052 |
| mixed | Typed scalar numeric loop with a fixed checksum | 1,062 / 1,548 |

The compiler case runs kwasm's own frontend and optimizer on each invocation.
The UI cases measure layout and host bindings. They exclude screen rendering.

### Warm time

| Guest | JVM µs | Paired Δ % [95% CI] | Native µs | Paired Δ % [95% CI] |
| --- | ---: | ---: | ---: | ---: |
| coremark | 154187.31 → 165328.71 | +0.9 [−8.2, +11.0] | 255212.02 → 256633.96 | +4.2 [−10.1, +20.7] |
| fuel | 170342.48 → 184388.53 | −6.4 [−19.8, +9.2] | 293581.95 → 270932.28 | −3.7 [−14.7, +8.7] |
| kotlin | 81871.95 → 81867.36 | −9.0 [−26.7, +12.9] | 152483.48 → 155606.18 | −2.1 [−11.8, +8.8] |
| compile | 14020.60 → 12214.77 | −8.8 [−32.7, +23.5] | 28237.81 → 30828.07 | +2.1 [−6.3, +11.2] |
| layout | 99.00 → 98.94 | +7.2 [−6.7, +23.2] | 239.94 → 217.70 | −7.5 [−15.5, +1.3] |
| scroll | 146.90 → 136.18 | −2.3 [−8.6, +4.5] | 335.18 → 358.74 | +5.4 [−4.4, +16.3] |
| suspend | 768.84 → 789.25 | −3.4 [−11.7, +5.6] | 248.90 → 252.55 | −2.4 [−7.8, +3.3] |
| state | 961.68 → 842.43 | −5.5 [−12.5, +2.0] | 264.46 → 242.09 | −3.5 [−16.0, +10.9] |
| mixed | 207.69 → 219.01 | +5.3 [−0.8, +11.7] | 186.77 → 193.80 | −1.3 [−5.6, +3.2] |

### Cold time

Decode includes validation. Preparation creates the store, links imports,
instantiates the guest and runs its start function where applicable.
Setup is the sum of decode, preparation and first invocation in each fresh
process. First invocation includes lazy planning.

| Host / guest | Decode ms | Prepare ms | First call ms | First Δ % [95% CI] | Setup Δ % [95% CI] |
| --- | ---: | ---: | ---: | ---: | ---: |
| jvm/coremark | 240.99 → 222.64 | 51.48 → 50.79 | 1247.28 → 1200.07 | +1.5 [−6.2, +9.7] | +1.1 [−6.1, +8.8] |
| native/coremark | 0.794 → 0.817 | 0.077 → 0.178 | 208.69 → 202.60 | +11.0 [−12.5, +40.8] | +10.9 [−12.4, +40.2] |
| jvm/fuel | 224.91 → 254.13 | 54.62 → 51.12 | 1388.30 → 1269.00 | +7.8 [−10.9, +30.3] | +7.0 [−10.7, +28.2] |
| native/fuel | 1.595 → 1.633 | 0.997 → 0.284 | 210.67 → 222.75 | +4.2 [−16.3, +29.7] | +3.7 [−17.2, +29.9] |
| jvm/kotlin | 2761.80 → 2835.16 | 623.16 → 633.60 | 1921.98 → 1962.93 | −0.4 [−8.9, +8.9] | −0.5 [−7.7, +7.2] |
| native/kotlin | 135.93 → 144.37 | 5.364 → 4.860 | 141.40 → 137.68 | +0.9 [−9.4, +12.3] | +2.5 [−3.1, +8.4] |
| jvm/compile | 2763.44 → 3417.32 | 202.08 → 181.16 | 1935.29 → 2122.50 | +12.7 [−1.5, +29.1] | +11.3 [+0.5, +23.3] |
| native/compile | 91.88 → 104.15 | 4.980 → 4.443 | 47.93 → 44.44 | −13.9 [−33.1, +10.7] | −2.7 [−15.7, +12.4] |
| jvm/layout | 3470.63 → 3243.34 | 213.52 → 204.02 | 17.69 → 19.63 | +3.5 [−24.9, +42.6] | +6.6 [−13.8, +31.8] |
| native/layout | 92.86 → 106.64 | 4.563 → 4.112 | 0.218 → 0.221 | −13.2 [−49.1, +47.9] | +7.2 [−5.6, +21.6] |
| jvm/scroll | 2419.94 → 2823.59 | 168.86 → 210.60 | 38.46 → 45.10 | +20.6 [−3.7, +51.1] | +8.4 [−2.8, +20.8] |
| native/scroll | 91.64 → 93.48 | 2.863 → 3.623 | 0.339 → 0.427 | +78.9 [−6.2, +241.0] | +6.1 [−6.3, +20.1] |
| jvm/suspend | 124.42 → 101.24 | 30.44 → 30.04 | 101.29 → 93.71 | −3.1 [−22.1, +20.4] | −9.8 [−21.4, +3.6] |
| native/suspend | 0.671 → 0.082 | 0.721 → 0.040 | 1.613 → 1.188 | −24.4 [−37.9, −8.0] | −33.7 [−51.4, −9.6] |
| jvm/state | 136.56 → 116.17 | 30.11 → 22.79 | 91.53 → 108.13 | +11.9 [−10.1, +39.4] | −4.5 [−16.2, +8.8] |
| native/state | 0.620 → 0.333 | 0.797 → 0.425 | 1.057 → 0.931 | +15.6 [−59.3, +228.0] | −11.7 [−75.3, +215.6] |
| jvm/mixed | 143.19 → 124.55 | 19.58 → 14.68 | 41.92 → 39.68 | +9.7 [−28.4, +68.1] | −11.1 [−26.6, +7.7] |
| native/mixed | 0.094 → 0.077 | 0.043 → 0.200 | 0.246 → 0.255 | +9.2 [+0.4, +18.7] | +2.7 [−16.7, +26.5] |

The JVM compiler workload spent +11.4% [+0.5, +23.6] on decode. Its
total cold process CPU time, including VM startup and exit, changed by
+2.3% [+0.3, +4.3]. The same module in the layout and scroll cases had
decode estimates of +7.3% [−13.7, +33.4] and +7.8% [−3.2, +20.1].
In the earlier comparison against `a0363a2`, JVM compiler setup changed
by +1.5% [−12.5, +17.9]. These data give the cost seen on a loaded
machine. They do not assign all elapsed time to the decoder.

### Peak memory

These are whole-process high-water resident sizes during warm trials,
including JIT and host runtime memory.

| Guest | JVM MiB | Paired Δ % [95% CI] | Native MiB | Paired Δ % [95% CI] |
| --- | ---: | ---: | ---: | ---: |
| coremark | 132.25 → 132.52 | +1.3 [−2.2, +5.0] | 18.09 → 18.14 | −1.4 [−4.2, +1.6] |
| fuel | 132.58 → 131.77 | +0.4 [−3.8, +4.9] | 18.12 → 18.16 | −2.2 [−7.8, +3.7] |
| kotlin | 163.09 → 162.12 | −1.9 [−13.4, +11.1] | 114.22 → 111.20 | −2.0 [−4.3, +0.4] |
| compile | 173.21 → 175.46 | −2.4 [−7.5, +3.0] | 71.84 → 70.62 | −0.2 [−5.1, +4.9] |
| layout | 207.86 → 210.52 | −0.1 [−9.1, +9.8] | 73.55 → 70.52 | −4.9 [−10.1, +0.5] |
| scroll | 186.93 → 182.12 | −1.9 [−6.2, +2.6] | 72.09 → 76.38 | +1.3 [−6.0, +9.2] |
| suspend | 129.52 → 131.01 | +2.01 [+0.04, +4.03] | 20.55 → 20.64 | +0.3 [−1.4, +2.1] |
| state | 137.75 → 135.51 | −1.2 [−2.9, +0.7] | 20.58 → 20.66 | +0.2 [−1.4, +1.8] |
| mixed | 95.04 → 96.25 | +1.7 [+0.6, +2.7] | 19.54 → 19.71 | +1.6 [−0.1, +3.2] |

### Plans and exits

All sizes below are bytes. Code, sites and scratch count primitive storage.
Fusion is the separate interpreter fusion table. Counters cover the source
store's first invocation. A separate replay of the older revision with
[entry and exit counters](https://github.com/Heapy/kwasm/commit/8c6444c)
reproduced the uninstrumented plans, result, heap counters and snapshot bytes.
The same table applies to both revisions and targets.

| Guest | Plans | Code | Sites | Scratch | IR | Fusion | Snapshot | Entries / exits |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| coremark | 30 | 8132 | 5024 | 160 | 19136 | 2227 | 0 | 145844 / 301 |
| fuel | 30 | 8132 | 5024 | 160 | 19136 | 2227 | 0 | 145844 / 301 |
| kotlin | 28 | 2704 | 1784 | 64 | 287544 | 14403 | 0 | 69446 / 0 |
| compile | 26 | 3176 | 2104 | 64 | 299600 | 23925 | 0 | 9517 / 0 |
| layout | 0 | 0 | 0 | 0 | 14496 | 146 | 0 | 0 / 0 |
| scroll | 1 | 120 | 80 | 44 | 14984 | 207 | 0 | 476 / 0 |
| suspend | 2 | 116 | 72 | 12 | 136 | 15 | 364 | 2 / 1 |
| state | 2 | 196 | 120 | 56 | 136 | 12 | 372 | 2 / 1 |
| mixed | 1 | 348 | 216 | 112 | 208 | 0 | 0 | 1 / 0 |

## Cold CLI

The Native [command](../samples/wasi-cli/) and its [JVM counterpart](tools/cold-cli/ColdCli.kt)
execute the same production Kotlin/WASI module with arguments `13 29`.
Every process must exit successfully and print exactly `sum = 42` and a
newline. Time includes process launch through exit. Each host ran 16 pairs.

| Host | Time ms | Paired Δ % [95% CI] | Peak RSS MiB | Paired Δ % [95% CI] |
|---|---:|---:|---:|---:|
| JVM | 418.18 → 448.95 | +0.7 [−8.9, +11.4] | 112.89 → 113.88 | −0.8 [−4.1, +2.6] |
| Native | 25.08 → 22.63 | −3.1 [−24.8, +24.9] | 20.81 → 20.77 | −0.2 [−0.3, −0.1] |

| Artifact | Before, bytes | After, bytes |
|---|---:|---:|
| Compressed JVM core JAR | 1,056,667 | 1,141,342 |
| Native release CLI | 3,141,464 | 3,301,752 |
| Native register study executable | 4,806,560 | 4,969,104 |

## Main regression checks

The [main checks](EXECUTION.md#main-regression-checks) cover 13 required
workloads plus local transfer and first invocation. Four pairs per workload
and host used 240 fresh benchmark processes. Each ran three warmups and five
measured 500 ms intervals. JMH used `-Xbatch -Xmx1g`. Native used the release
profile with GC after each interval. The [driver](tools/regression_pairs.py)
checks the selected benchmark, settings and all raw samples. Each process
contributes one mean. The two checkpoint settings are enabled (on) and
compiled-out equivalent (off). The latter is a measurement control.
First invocation includes store creation, instantiation and lazy planning
of an already decoded module. Load includes decoding and validation.

| Workload | JVM µs | Paired Δ % [95% CI] | Native µs | Paired Δ % [95% CI] |
| --- | ---: | ---: | ---: | ---: |
| Fibonacci, on | 153,597 → 174,941 | +12.6 [−12.0, +44.2] | 364,644 → 359,948 | +0.5 [−29.5, +43.3] |
| Fibonacci, off | 207,591 → 638,388 | +120.4 [−45.1, +784.7] | 344,356 → 332,185 | −4.0 [−25.5, +23.8] |
| Rotate and XOR, on | 317.40 → 278.18 | −8.9 [−34.5, +26.8] | 287.74 → 286.68 | +0.7 [−4.1, +5.7] |
| Rotate and XOR, off | 271.97 → 258.64 | +3.3 [−16.6, +27.9] | 281.69 → 283.03 | −0.2 [−3.4, +3.2] |
| JSON parser, on | 9.843 → 10.58 | +2.3 [−27.5, +44.2] | 7.509 → 7.451 | +3.0 [−8.9, +16.6] |
| JSON parser, off | 10.37 → 9.998 | −1.2 [−22.6, +26.2] | 8.092 → 9.471 | +15.3 [−2.0, +35.7] |
| Host to guest, on | 0.557 → 0.578 | +11.3 [−11.4, +40.0] | 2.574 → 2.670 | +5.3 [−26.6, +51.0] |
| Host to guest, off | 0.565 → 0.723 | +9.5 [−31.9, +76.1] | 2.523 → 2.334 | −7.1 [−24.0, +13.5] |
| Guest to host | 0.559 → 0.574 | −0.1 [−17.8, +21.3] | 2.701 → 2.528 | +0.6 [−15.0, +19.0] |
| Suspending import | 0.659 → 0.691 | −11.9 [−50.9, +58.2] | 4.563 → 4.605 | +0.8 [−28.6, +42.2] |
| Load 5 MiB | 496.17 → 313.02 | −46.3 [−74.5, +13.3] | 1,331.81 → 652.55 | −51.1 [−58.0, −43.2] |
| Capture 64 MiB | 2,794.36 → 2,505.49 | −3.4 [−23.0, +21.2] | 5,313.54 → 5,217.38 | +0.5 [−6.9, +8.4] |
| Restore 64 MiB | 2,723.22 → 2,800.09 | +3.1 [−11.3, +19.8] | 5,294.33 → 6,325.02 | +13.0 [−8.6, +39.8] |
| Local transfer, on | 36.02 → 35.34 | −5.6 [−41.3, +51.7] | 41.10 → 57.77 | +22.8 [−32.8, +124.4] |
| First invocation, on | 4.115 → 4.278 | +7.3 [−9.2, +26.9] | 11.05 → 11.59 | −0.7 [−19.6, +22.6] |

### Follow-up on the initial comparison

At [a0363a2](https://github.com/Heapy/kwasm/commit/a0363a2), an earlier
four-pair run against the same baseline found +13.0% [+2.9, +24.0] for the
Native 5 MiB load. This fixture has a single custom section. The decoder
copied the payload a second time even though it owned the module bytes.
[Bounded ranges](../wasm-core/src/io/heapy/kwasm/binary/ByteReader.kt)
now avoid that copy for whole modules. The Kotlin/WASI and compiler guests
contain 1,221,928 and 644,324 bytes of custom section bodies respectively.
CoreMark has none. Process RSS also depends on allocator and GC behavior.

In the comparison against `51b30ae`, every pair favored the revised loader on both
hosts. The estimated change was −51.1% [−58.0, −43.2] on Native and
−46.3% [−74.5, +13.3] on JVM. The JVM interval still allows a slowdown.
The older and newer runs had different baseline times, so compare builds
within each set of pairs. These results include all intervening changes
and do not isolate the effect of this one fix.

The largest positive estimate was the JVM Fibonacci control with checkpoints
compiled out. Three of four candidate forks were slow in each comparison.
The earlier change was +80.0% [−15.4, +282.9], the later one +120.4%
[−45.1, +784.7]. The corresponding estimates with checkpoints enabled
were −2.1% [−14.3, +11.7] and +12.6% [−12.0, +44.2]. Do not use the
unstable control to estimate the cost of checkpoints.

### Recursive dispatch follow-up

With HotSpot compilation logging enabled, all four additional pairs
reproduced the Fibonacci slowdown with checkpoints off. Process means
ranged from 156.5 to 163.5 ms at `24e6ae0` and 372.1 to 381.0 ms at
`51b30ae`. Both versions reached C2 for `RegisterExecutionKt.execute`.
The logs alone do not identify the compiler decision responsible.

[The change](../wasm-core/src/wasm/core/RegisterExecution.kt) moves the two
unmetered recursive i32 loops into separate methods, one per checkpoint
setting. The JVM bytecode for `execute` went from 6,693 bytes at the baseline
to 6,855 at `51b30ae` and 873 at `2ff628d`. The two extracted methods
occupy 3,155 and 2,853 bytes. At `2ff628d` the core JAR is 1,140,355 bytes, the
Native CLI 3,301,896 and the Native study executable 4,969,232.

The following eight pairs compare `51b30ae` and `2ff628d` directly. Only
the placement of these two loops changed in the runtime. All 64 benchmark
processes used the main-check settings above without compilation logging.

| Fibonacci | JVM ms | Paired Δ % [95% CI] | Native ms | Paired Δ % [95% CI] |
|---|---:|---:|---:|---:|
| On | 208.22 → 190.72 | −7.3 [−14.9, +0.9] | 391.91 → 386.08 | −8.0 [−17.3, +2.4] |
| Off | 455.44 → 170.93 | −50.7 [−67.6, −25.1] | 407.86 → 370.15 | −7.9 [−18.1, +3.6] |

Before the split, six of eight JVM control processes averaged 419–511 ms
and the other two averaged 144–154 ms. All eight averaged 140–206 ms
afterwards. Only this control had an interval excluding zero. This targeted
check leaves the multi-workload `SUSP-5` budget unevaluated.

### Compiler and CoreMark repeat

A further eight pairs against the original `24e6ae0` baseline used the
`2ff628d` build and 128 fresh processes. The pilot selected 33 / 14
compiler calls and 3 / 2 CoreMark calls for JVM / Native respectively.
One-minute load at warm launch ranged from 27.3 to 75.0. All measured
results, plan sizes and register counters agreed with the main comparison.

| Host / guest | Setup ms | Setup Δ % [95% CI] | First Δ % [95% CI] | Warm ms | Warm Δ % [95% CI] | Warm RSS Δ % [95% CI] |
|---|---:|---:|---:|---:|---:|---:|
| jvm/compile | 5609.96 → 6224.33 | +12.3 [+1.5, +24.3] | +9.0 [−3.3, +22.9] | 17.18 → 12.46 | −20.6 [−34.1, −4.3] | −1.2 [−3.7, +1.4] |
| native/compile | 157.69 → 165.61 | −10.2 [−22.8, +4.4] | −15.6 [−38.6, +16.0] | 39.11 → 38.79 | −1.3 [−8.7, +6.7] | −1.2 [−2.7, +0.2] |
| jvm/coremark | 1626.27 → 1779.15 | +5.5 [−10.7, +24.7] | +11.8 [−6.6, +33.8] | 177.79 → 160.24 | −2.7 [−24.1, +24.6] | +0.6 [−1.0, +2.3] |
| native/coremark | 229.35 → 230.68 | +7.7 [−8.3, +26.5] | +9.2 [−6.3, +27.2] | 355.91 → 321.18 | −7.1 [−18.8, +6.3] | +1.6 [−0.8, +4.0] |

The JVM compiler setup regression repeated. Decode and validation took
15.8% longer [1.1, 32.6] and cold process CPU time rose 4.3% [2.5, 6.2].
The improvement in warm compiler time is specific to this repeat. Both
builds differ in many ways, and calibration and load varied between studies.

### Decoder and validator follow-up

The [decoder](../wasm-core/src/io/heapy/kwasm/binary/Decoder.kt) now
reads each opcode once. Shorter methods handle individual families in
both decoding and [validation](../wasm-core/src/io/heapy/kwasm/binary/Validator.kt).
Four diagnostic JVM pairs on the compiler guest compared `2ff628d` with
`9c91a44`. HotSpot compiled `readInstr` 26 → 16 times per launch and
`validateInstruction` 12 → 8 times. Total bytecodes compiled, including
the new helpers and recompilations, went from 737,890 to 669,904–669,918.
The change in cold process CPU time was −6.3% [−11.6, −0.6] with logging
enabled. Setup elapsed time was inconclusive at +0.0% [−20.9, +26.4].

The eight pairs below isolate the new frontend against `3cfa35c` without
compilation logging. Both builds include the dot-product correction.
The 128 measured processes used 15 / 8 compiler calls and 3 / 2 Kotlin/WASI
calls per warm interval on JVM / Native. One-minute load ranged from
36.4 to 67.1. Plans, guest results and register counters agreed. CPU
counts user and system time of the entire cold process. All other times
are elapsed. Each change is a percentage with a 95% interval.

| Host / guest | Decode ms | Decode Δ | Setup ms | Setup Δ | CPU ms | CPU Δ | First Δ | Warm Δ | Warm RSS Δ |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| jvm/compile | 3208.20 → 2725.30 | −17.4 [−33.4, +2.4] | 5500.79 → 5051.42 | −12.8 [−29.4, +7.6] | 4546.00 → 4122.19 | −8.7 [−11.9, −5.4] | −6.8 [−27.5, +19.8] | +2.1 [−21.1, +32.1] | +0.2 [−1.0, +1.4] |
| native/compile | 104.19 → 101.29 | −5.8 [−18.6, +8.9] | 151.15 → 150.36 | +1.7 [−13.0, +18.9] | 167.41 → 153.87 | −5.1 [−14.1, +4.8] | +17.7 [−6.5, +48.1] | +4.1 [−8.6, +18.5] | −1.6 [−5.6, +2.6] |
| jvm/kotlin | 3021.97 → 3102.48 | +1.6 [−17.9, +25.6] | 5814.43 → 6134.64 | +2.5 [−15.3, +24.1] | 4637.87 → 4464.94 | −3.3 [−5.0, −1.6] | +1.2 [−19.9, +27.8] | +9.1 [−17.6, +44.4] | −3.1 [−12.1, +6.8] |
| native/kotlin | 132.08 → 134.40 | −1.8 [−9.2, +6.3] | 273.54 → 298.18 | +9.3 [−2.3, +22.3] | 302.89 → 301.95 | −0.9 [−3.5, +1.7] | +19.8 [−2.2, +46.7] | −0.6 [−13.6, +14.3] | +0.0 [−3.1, +3.2] |

All 16 JVM pairs used less CPU after the change. Every elapsed-time and
Native CPU interval includes zero. In particular, the Native first-call
intervals still admit substantial regressions. The compressed JVM core
JAR went from 1,140,442 to 1,143,134 bytes, the Native CLI from 3,301,944
to 3,301,640 and the Native study executable from 4,969,296 to 4,968,992.

### Final comparison with the pre-SIMD revision

The same CLI guest ran in 16 more pairs per host from `24e6ae0` and
`9c91a44`. All 64 processes produced the expected output. JVM launches
used default compiler settings. The Native timing estimate is imprecise.

| Host | Time ms | Paired Δ % [95% CI] | Peak RSS MiB | Paired Δ % [95% CI] |
|---|---:|---:|---:|---:|
| JVM | 364.70 → 352.66 | −6.30 [−10.17, −2.26] | 113.56 → 108.73 | −4.70 [−7.23, −2.10] |
| Native | 23.19 → 23.56 | +14.15 [−13.22, +50.17] | 20.83 → 20.77 | −0.28 [−0.38, −0.19] |

#### Compiler and CoreMark

The same two revisions ran eight pairs per host and workload, 128 fresh
processes in total. The pilot selected 34 / 7 compiler calls and 2 / 2
CoreMark calls per warm interval on JVM / Native. One-minute load ranged
from 19.1 to 45.2. Plans, entry and exit counts, heap counters and results
matched the main comparison. Each change is a percentage with a 95% interval.

| Host / guest | Setup ms | Setup Δ | Cold CPU ms | CPU Δ | Warm ms | Warm Δ | Decode Δ | First Δ | Warm RSS Δ |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| jvm/compile | 4635.60 → 4048.34 | −10.5 [−26.3, +8.6] | 4230.69 → 4001.64 | −5.3 [−10.6, +0.2] | 9.10 → 10.42 | +3.6 [−11.9, +21.8] | −13.5 [−30.3, +7.3] | −7.0 [−22.2, +11.2] | +2.5 [−3.8, +9.3] |
| native/compile | 142.37 → 129.84 | −6.6 [−15.4, +3.2] | 162.26 → 153.91 | −5.3 [−9.4, −1.0] | 23.90 → 24.53 | +0.2 [−9.1, +10.5] | −7.4 [−18.5, +5.2] | −9.3 [−28.7, +15.3] | −4.3 [−6.9, −1.6] |
| jvm/coremark | 1269.24 → 1258.61 | −2.7 [−11.2, +6.8] | 1350.38 → 1384.85 | +0.9 [−3.2, +5.3] | 155.88 → 136.47 | −8.7 [−22.4, +7.3] | −11.0 [−26.7, +8.0] | −0.3 [−7.7, +7.8] | +2.5 [−0.3, +5.4] |
| native/coremark | 203.73 → 202.99 | −10.0 [−23.4, +5.7] | 204.98 → 206.29 | −3.4 [−10.3, +4.1] | 241.84 → 233.49 | −2.4 [−20.9, +20.4] | −14.9 [−33.9, +9.6] | −9.9 [−23.5, +5.9] | +0.4 [−0.2, +1.0] |

In this repeat, the JVM compiler setup interval includes zero and extends
to +8.6%. Warm intervals extend to +21.8% for the JVM compiler guest and
+20.4% for Native CoreMark. These data do not establish equivalence.
Native compiler process CPU time and peak RSS decreased. Cold RSS changed
by −3.0% [−4.7, −1.2] for the Native compiler guest and +1.1% [+0.8, +1.3]
for Native CoreMark. Compare changes within each run. Load and calibrated
work varied between runs.

## Protocol

Apple M4 Max, macOS 27.2.1, Corretto 17.0.21.1, Kotlin 2.5.0, Kotlin/Native
release and validated stack checks off. An arrow shows the two process
medians. Paired changes use the geometric mean of within-pair time or RSS
ratios and a two-sided Student t interval on log ratios. Positive values
mean higher cost. The order alternated in blocks of AB, BA, BA, AB.

Each scalar workload and host ran eight pairs. Each arm ran a single cold
call and a separate process with three warmups and five measured intervals.
A 300 ms pilot on the old build chose the fixed call counts. The JVM used
`-Xms64m -Xmx512m -Xbatch`. The [driver](tools/paired_study.py) kept all 288
cold/warm observations from 576 processes. One-minute load averages at warm
process launch ranged from 16.2 to 79.3. Treat the results as local evidence.

The paired driver rechecks guest results, invocation counts, snapshots,
timings and plans against the reference, cold and warm logs before writing
`summary.json`. To regenerate the JSON from an existing run, use
`python3 benchmarks/tools/paired_study.py --report RESULTS`. Process CPU,
elapsed time and RSS come from the parent process's `runs.jsonl`.

| Shared input | SHA-256 |
|---|---|
| CoreMark | `77da1d88a16d432a6c74d3e60d1e239003f2adc1e50b31125507bb8e175af05a` |
| Kotlin/WASI tests | `94285a46be195017b77a18f0fb7982e5182ebc8dc6c83e3409389c75c3fcc331` |
| Compiler and UI | `85182e56ff4f54c6c3263b97c053fcb4050069ec1743da224cd9edfea64e89ce` |
| CLI | `e27b6b4fd1a8edee58072c8165272981585f2f6b37de4e5552423374a6dc13cf` |

### Reproduction on Apple silicon

Use JDK 17, Kotlin 2.5.0 on PATH and the current tools. Set `before`,
`after` and `fixed` to the absolute paths of checkouts at `24e6ae0`,
`51b30ae` and `2ff628d`, respectively. Set `previous` to `3cfa35c` and
`current` to `9c91a44` for the final repeat. Preserve guest binaries if
you need the exact hashes above. Newly compiled Kotlin guests can differ.

```bash
tools="$PWD/benchmarks/tools"
out="$PWD/build/core-comparison"
mkdir -p "$out"
(cd "$before" && python3 "$tools/register_study.py" build "$out/A" --only-c)
(cd "$after" && python3 "$tools/register_study.py" build "$out/B" --only-c --guests "$out/A")
python3 "$tools/paired_study.py" "$out/A" "$out/B" "$out/guests" \
  --cases coremark fuel kotlin compile layout scroll suspend state mixed --blocks 2 --ms 300

export KWASM_COREMARK_WASM="$out/A/coremark.wasm"
for root in "$before" "$after" "$fixed" "$current"; do
  (cd "$root" && ./gradlew --no-configuration-cache -I "$tools/regression-classpath.gradle" \
    -Pkwasm.registerVariant=C -Pkwasm.validatedStackChecks=false \
    :benchmarks:saveRegressionClasspath :benchmarks:linkMacosArm64BenchmarkReleaseExecutableMacosArm64 \
    :samples-wasi-cli:linkReleaseExecutableMacosArm64 :samples-wasi-cli:compileProductionExecutableKotlinWasmWasi)
done
bash "$tools/cold-cli/build.sh" "$out/A/C" "$out/cliA" --inert-v128
bash "$tools/cold-cli/build.sh" "$out/B/C" "$out/cliB"
cli=samples/wasi-cli/build/bin/macosArm64/releaseExecutable/kwasm.kexe
guest=samples/wasi-cli/build/compileSync/wasmWasi/main/productionExecutable/kotlin/kwasm-samples-wasi-cli.wasm
python3 "$tools/cold-cli/compare.py" "$before/$guest" "$out/cold" \
  --jars "$out/cliA" "$out/cliB" --stages "$out/A/C" "$out/B/C" --native "$before/$cli" "$after/$cli"
python3 "$tools/regression_pairs.py" "$out/regressions" --before "$before" --after "$after" \
  --coremark "$KWASM_COREMARK_WASM"

(cd "$fixed" && python3 "$tools/register_study.py" build "$out/fixed" --only-c --guests "$out/A")
python3 "$tools/regression_pairs.py" "$out/recursive" --before "$after" --after "$fixed" \
  --coremark "$KWASM_COREMARK_WASM" --blocks 2 --cases fib35CheckpointEnabled fib35CheckpointCompiledOutEquivalent
python3 "$tools/paired_study.py" "$out/A" "$out/fixed" "$out/followup" \
  --cases compile coremark --blocks 2 --ms 300

(cd "$previous" && python3 "$tools/register_study.py" build "$out/previous" --only-c --guests "$out/A")
(cd "$current" && python3 "$tools/register_study.py" build "$out/current" --only-c --guests "$out/A")
python3 "$tools/paired_study.py" "$out/previous" "$out/current" "$out/frontend" \
  --cases compile kotlin --blocks 2 --ms 300
python3 "$tools/paired_study.py" --report "$out/frontend"
bash "$tools/cold-cli/build.sh" "$out/current/C" "$out/cliCurrent"
python3 "$tools/cold-cli/compare.py" "$before/$guest" "$out/currentCold" \
  --jars "$out/cliA" "$out/cliCurrent" --stages "$out/A/C" "$out/current/C" --native "$before/$cli" "$current/$cli"
python3 "$tools/paired_study.py" "$out/A" "$out/current" "$out/currentGuests" \
  --cases compile coremark --blocks 2 --ms 300
```

For the separate HotSpot diagnostic, add `-jvmArgsAppend` with
`-XX:+UnlockDiagnosticVMOptions -XX:+LogCompilation -XX:LogFile=hotspot-%p.xml`
to the JMH command for the control in the first two builds. For the
frontend diagnostic run the following command with `stage` set to
`"$out/fixed"` and `"$out/current"` in the paired order above. Count
compilation tasks by method in each XML file and compare the total
compiled bytecodes in the VM's compilation report.

```bash
KWASM_STUDY_GUEST="$out/A/guest.wasm" java -Xms64m -Xmx512m -Xbatch \
  -XX:+UnlockDiagnosticVMOptions -XX:+CITime -XX:+LogCompilation -XX:LogFile=hotspot-%p.xml \
  -cp "$stage/C/jvm/classes:$stage/C/jvm/lib/*" io.heapy.kwasm.benchmarks.study.RegisterStudyKt compile 0 0 1
```
