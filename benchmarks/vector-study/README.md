# Vector kernel study

The [whole-loop study](LOOPS.md) compares dispatch, pinning and platform
kernels, including the cost of profiling. Keep the common VM as the default.
Repeated SIMD mixing benefits from a single precompiled loop. Check the
workload's coverage and startup cost before installing a compiler.

For a host, use the [optional library](../../wasm-core/EXECUTION.md#optional-vector-kernels)
with `-Pkwasm.vector=true`. The study flag `-Pkwasm.vectorStudy=true`
includes the library and adds the measurement harness and experimental
ASM and Clang generators. Android keeps the portable Kotlin path.

## What changes between runs

The [audio guest](../fixtures/audio/Audio.kt) adds two streams of 8,192
signed samples with 32-bit wraparound. It is the same 90-byte SIMD module
in every mode. All modes use the same validated SSA and register schedule C.
The [optional lowering](../../wasm-core/EXECUTION.md#optional-vector-kernels)
can replace a single arithmetic expression or its enclosing counted loop.
The copy and fill controls use the same induction step and sample count.

| Mode | Implementation |
|---|---|
| `vm` | Portable VM with load fusion enabled |
| `profile` | Same VM with function, backedge, rejection and exit counters |
| `loop-kotlin` | One guarded Kotlin loop over all eligible vectors |
| `loop-vector` | JVM Vector API loop with the same backedge polls |
| `repin-*` | Native Kotlin loop with one pin and one C operation per vector |
| `pinned-*` | Native Kotlin loop with one pin per region and one C operation per vector |
| `loop-neon`, `loop-sse2`, `loop-sse41`, `loop-avx2` | One pinned C loop per unmetered region. Metered arithmetic uses the Kotlin fuel ledger and one pin. |
| `scalar` | One guarded kernel invocation, four Kotlin lane operations. Controls for the change in dispatch and bounds checks. |
| `vector` | [JDK 17 Vector API](https://docs.oracle.com/en/java/javase/17/docs/api/jdk.incubator.vector/jdk/incubator/vector/IntVector.html) with `SPECIES_128` and little-endian byte arrays |
| JVM `generated` | [ASM](src/jvmMain/kotlin/io/heapy/kwasm/study/Backend.jvm.kt) emits a hidden class per expression with constant offsets and a direct call to [one operation](../../wasm-vector/src/jvmMain/java/io/heapy/kwasm/vector/VectorOps.java) |
| `neon` | AOT ARM64 NEON on macOS, Linux and iOS |
| `sse2`, `sse41`, `avx2` | AOT x86-64 [intrinsics](../../wasm-vector/src/nativeInterop/cinterop/kwasm_vector.h), selected only when supported. SSE2 combines even and odd unsigned products into four low words. SSE4.1 and AVX2 use packed low multiplication. All use 128 bits. |
| Native `generated` | A desktop [Clang prototype](src/nativeInterop/cinterop/compile.h) compiles a fixed vector expression into a temporary shared library. `dlopen` loads it and the compiler cache owns the handle. |

Arithmetic kernels support `i32x4.add`, `i32x4.sub` and `i32x4.mul` with
lane wraparound. Copy and constant fill use 128-bit `LongVector` transfers
on JVM and the same C loop across Native ISAs. Metered Native transfers
use the portable Kotlin leaf. Each iteration completes all reads before
its write, including for overlapping unaligned vectors.
Operations such as `swizzle` and `i64x2.mul`
stay in the common VM. No tier changes Relaxed SIMD or the snapshot profile.

One [thread-confined compiler](src/commonMain/kotlin/io/heapy/kwasm/study/Backend.kt)
caches up to 32 shapes keyed by operation, displacements and fill bits. Code can be
shared by multiple stores. Stop all stores before closing the compiler.
The VM owns the PC, frame, fuel and guest memory bounds. A loop polls
between vectors and returns the first unprocessed base. The leaf receives
the current array and base and holds a Native guest pin for one call. All
values live across that call stay in VM slots. A vector takes
four 32-bit banks, 16 bytes in total. Clang and HotSpot own physical FP
and vector register aliasing and any machine spills. No vector or function
pointer crosses a suspension boundary.

The Native prototype uses `/usr/bin/clang` and a private temporary directory.
It requires a host that permits compiler execution and loading the resulting
library. kwasm requests no writable executable pages. This tests the
ordinary loader on desktop Linux and macOS. It does not evaluate a hardened
[Apple JIT deployment](https://developer.apple.com/documentation/apple-silicon/porting-just-in-time-compilers-to-apple-silicon).
[iOS](https://support.apple.com/guide/security/sec15bfe098e/web) excludes the compiler and loader implementation at build time.

## Earlier single-operation results on Apple silicon

[Runtime and study revision](https://github.com/Heapy/kwasm/commit/f5d1d7d),
M4 Max, macOS 27.2.1, Corretto 17.0.21.1 with `-Xbatch` and Kotlin 2.5.0
release builds. The paired percentages below measure elapsed time. Negative
means faster. The two comparisons distinguish the full change from the
additional effect of hardware operations after grouping the instructions.

| Host and mode | Warm µs/call | vs VM % [95% CI] | vs scalar kernel % [95% CI] |
|---|---:|---:|---:|
| JVM vm | 53.60 | — | — |
| JVM scalar | 34.22 | −35.9 [−38.4, −33.2] | — |
| JVM vector | 17.32 | −67.5 [−68.4, −66.6] | −49.3 [−51.0, −47.5] |
| JVM generated | 17.33 | −67.3 [−68.7, −65.8] | −49.0 [−51.4, −46.4] |
| Native vm | 55.25 | — | — |
| Native scalar | 56.89 | +2.2 [−5.3, +10.3] | — |
| Native neon | 38.59 | −28.5 [−35.9, −20.3] | −30.1 [−37.1, −22.3] |
| Native generated | 39.40 | −30.6 [−35.1, −25.8] | −32.1 [−36.6, −27.2] |

| Host and mode | Decode ms | Link ms | First call ms | Of which code preparation ms | Generated bytes | Peak MiB |
|---|---:|---:|---:|---:|---:|---:|
| JVM vm | 55.393 | 1.965 | 32.283 | — | 0 | 96.79 |
| JVM scalar | 53.556 | 1.833 | 26.340 | 0.402 | 0 | 95.99 |
| JVM vector | 50.653 | 1.760 | 64.877 | 0.617 | 0 | 98.71 |
| JVM generated | 50.801 | 1.820 | 68.512 | 5.191 | 308 | 100.12 |
| Native vm | 0.064 | 0.009 | 0.114 | — | 0 | 18.98 |
| Native scalar | 0.063 | 0.009 | 0.114 | <0.001 | 0 | 19.22 |
| Native neon | 0.063 | 0.009 | 0.103 | <0.001 | 0 | 19.19 |
| Native generated | 0.064 | 0.009 | 246.026 | 245.855 | 16,776 | 38.98 |

The generated JVM class changed warm time by +0.6% [−3.1, +4.5] relative
to the existing Vector API method. The generated library changed it by
−2.9% [−9.6, +4.4] relative to NEON. Using the first-call difference and
steady-state savings relative to the portable VM, the JVM Vector API would
need roughly 900 mixes to repay startup and the Native compiler about
15,500. These ratios ignore warmup and are specific to this guest.

Generated bytes count classfile or shared-library bytes, excluding HotSpot's
code cache. AOT routines ship in the study binary. Peak RSS includes the host
runtime and can include compiler activity. The VM's code / site / scratch
payloads were 120 / 64 / 48 bytes and each kernel plan used 84 / 48 / 32
plus one binding budgeted at 48 bytes. The mixer has no side exits. No
eligible kernel occurred in the 482 SIMD modules scanned from the official
`module` commands. This workload cannot establish a general application win.

## Earlier cross-platform checks

The [Linux x64 job](https://github.com/Heapy/kwasm/actions/runs/50649262592/job/156286865422)
ran five checked tests on each runtime and eight rounds per mode on
Ubuntu 24.04 with Temurin 17. The release executable contained `paddd`,
`psubd` and two `pmuludq` operations on the SSE2 path, `pmulld` on SSE4.1
and `vpaddd`, `vpsubd` and `vpmulld` on AVX2. Both C2 diagnostic runs
emitted `vpaddd`. The Clang template emitted `paddd`. Every managed
allocation probe returned 0 / 0 / 0.

| Linux x64 | Warm µs/call | vs VM % [95% CI] | First call ms | Peak MiB |
|---|---:|---:|---:|---:|
| JVM vm | 63.29 | — | 28.901 | 79.55 |
| JVM scalar | 47.37 | −25.6 [−27.0, −24.1] | 24.873 | 79.92 |
| JVM vector | 22.34 | −65.2 [−66.1, −64.3] | 59.556 | 86.56 |
| JVM generated | 20.64 | −66.4 [−68.2, −64.4] | 65.669 | 89.48 |
| Native vm | 66.63 | — | 0.133 | 21.04 |
| Native scalar | 62.78 | −6.2 [−8.7, −3.7] | 0.133 | 21.28 |
| Native sse2 | 51.07 | −21.9 [−25.8, −17.8] | 0.119 | 21.29 |
| Native sse41 | 51.06 | −20.6 [−27.4, −13.2] | 0.120 | 21.16 |
| Native avx2 | 50.93 | −23.8 [−24.3, −23.2] | 0.116 | 21.29 |
| Native generated | 51.19 | −21.5 [−25.9, −16.9] | 48.084 | 86.06 |

The Linux JVM generated 308 bytes in 5.26 ms, changing warm time by
−3.4% [−9.0, +2.6] versus the direct Vector API method. The Native
compiler produced a 15,240-byte library in 47.89 ms for a +0.6%
[−7.7, +9.6] change versus SSE2. These results also favor AOT operations
over compilation for this region.

The [Apple CI job](https://github.com/Heapy/kwasm/actions/runs/50649262592/job/156286865417)
passed five backend tests each on macOS and the iOS simulator. The iOS device
target was compiled only. Over eight rounds on macOS, Vector API changed
warm time by −57.2% [−73.1, −32.0] and NEON by −9.4% [−18.3, +0.3]
versus each portable VM. The NEON interval includes zero. Code generation
changed time by −18.1% [−40.2, +12.1] versus Vector API and +3.0%
[−7.2, +14.4] versus NEON. Both JVM paths, the Native binary and the
Clang template contained `add.4s`. All leaf allocation probes returned
0 / 0 / 0. No iOS timing or device result is inferred from macOS.

### Repeat measurements

The [Linux x64 rerun](https://github.com/Heapy/kwasm/actions/runs/50651822668/job/156294887700)
at [51b30ae](https://github.com/Heapy/kwasm/commit/51b30aed4ef95d84e87b97a3f93712b5b4f7e16a)
measured eight new rounds. Vector API changed warm time by −63.9%
[−64.0, −63.7] versus the VM. The generated class improved on Vector API
by 1.1% [0.7, 1.5], with a first call of 75.6 ms versus 68.1 ms.
The Native changes were −20.0% [−20.7, −19.3] for SSE2, −20.0%
[−20.7, −19.2] for SSE4.1 and −19.7% [−20.5, −18.9] for AVX2.
The generated library changed warm time by +4.6% [−1.3, +10.9] relative
to SSE2. The two Linux runs used different runners. Compare paired changes
within a run.

In the [macOS rerun](https://github.com/Heapy/kwasm/actions/runs/50651822668/job/156294887461)
Vector API changed warm time by −65.6% [−69.9, −60.6] and NEON by +3.5%
[−3.2, +10.6] versus the VM. The Native compiler added 70.3 ms of startup
and increased warm time by 6.1% [2.4, 10.0] versus the VM. Relative to the
precompiled operation, generation changed JVM time by −4.7% [−22.1, +16.6]
and Native time by +2.5% [−3.1, +8.6]. All four runtime and target pairs
in the two reruns passed the five tests and the allocation probes again
reported 0 / 0 / 0 on both desktop hosts.

Each revision below ran eight more rounds on Linux and on macOS.
Each entry compares warm mixer time with that job's portable VM.

| Revision | Linux x64 Vector API | Linux x64 SSE2 | macOS Vector API | macOS NEON |
|---|---:|---:|---:|---:|
| `2ff628d` | [−65.4%](https://github.com/Heapy/kwasm/actions/runs/50657969384/job/156314128139) [−66.3, −64.5] | −23.6% [−25.0, −22.1] | [−67.7%](https://github.com/Heapy/kwasm/actions/runs/50657969384/job/156314128190) [−71.2, −63.8] | −26.9% [−34.0, −18.9] |
| `3cfa35c` | [−64.0%](https://github.com/Heapy/kwasm/actions/runs/50659595391/job/156319182682) [−64.2, −63.9] | −19.9% [−20.6, −19.2] | [−67.5%](https://github.com/Heapy/kwasm/actions/runs/50659595391/job/156319182678) [−73.3, −60.3] | −26.1% [−34.6, −16.5] |
| `9c91a44` | [−65.9%](https://github.com/Heapy/kwasm/actions/runs/50662946193/job/156329591885) [−66.4, −65.3] | −16.7% [−17.0, −16.5] | [−64.5%](https://github.com/Heapy/kwasm/actions/runs/50662946193/job/156329591959) [−69.9, −58.2] | −22.3% [−34.1, −8.4] |

The last three Apple jobs reproduced the local NEON benefit. The first two
had intervals spanning zero. Across the five jobs, the median macOS Native
VM time ranged from 83.46 to 106.02 µs per call. Keep platform selection
explicit and measure on the deployment hardware.

At `9c91a44` generated JVM code changed warm time by −0.3% [−2.1, +1.4]
on Linux and −8.9% [−22.4, +7.0] on macOS versus the Vector API method.
On Native, compilation took 56.9 ms on Linux and 109.9 ms on macOS.
The resulting code took 6.8% longer [5.9, 7.7] than SSE2 on Linux and
changed time by −11.0% [−21.9, +1.3] relative to NEON on macOS. Across
the five revisions all 720 trials reported 11,265 plan entries and zero
side exits. All 70 managed allocation probes reported 0 / 0 / 0.

### Evidence and limits

- [Backend tests](src/commonTest/kotlin/io/heapy/kwasm/study/BackendTest.kt)
  compare all three operations against stepping at 16 alignments, including
  overlap, faults in each access and growth in an imported call. They also
  exercise live vectors, raw FP values, pause, cancellation and reentry.
  At every fuel prefix the test compares snapshot bytes with the ordinary VM
  and resumes the image with no compiler or cached plan.
- In the single-operation experiment a separate probe verified 2,048 leaf
  calls, one register entry and zero exits. Per trial, 11,265 invocations entered the register
  VM and none exited early. A second store reused the one compiled shape
  and checked its own output. All 8,192 samples are checked after the first
  call and every warm interval.
- [HotSpot inspection](hotspot.py) isolated `VectorOps.add` in C2 with
  inlining disabled for the diagnostic run. Both JVM paths emitted
  `add.4s v16, v17, v16`. The [Native check](assembly.sh) found `add.4s`,
  `sub.4s` and `mul.4s` in the release executable. The Clang add template
  compiled to two vector loads, a packed add and one vector store.
- Allocation probes warm each leaf for 500,000 vectors and take the minimum
  of three readings at 0, 100,000 and 1,000,000 vectors. Loop probes group
  up to 2,048 vectors per call. The JVM uses per-thread
  allocated bytes. Native measures heap growth between consecutive collections,
  checking the epoch and rejecting intervening collections. Both reported
  0 / 0 / 0 in all modes tested locally. A retained 64 KiB array registered
  65,552 bytes on JVM and 262,144 on Native. Native accounting has page
  granularity. These checks cover managed allocation in steady-state leaves.
  Linkage, compilation and the embedding calls allocate separately.

### Reproduce

Run from the repository root with JDK 17 and a matching host toolchain.
On Linux x64 substitute `LinuxX64` for `MacosArm64` in the release task,
use `linuxX64Test` and select the `linuxX64` executable. For the iOS
simulator add `:vector-study:iosSimulatorArm64Test` on Apple silicon.

```bash
study=benchmarks/vector-study
./gradlew -Pkwasm.vectorStudy=true -Pkwasm.validatedStackChecks=true \
  :vector:jvmTest :vector:macosArm64Test \
  :vector-study:jvmTest :vector-study:macosArm64Test
./gradlew -Pkwasm.vectorStudy=true -Pkwasm.validatedStackChecks=false \
  :vector-study:stageJvm :vector-study:linkReleaseExecutableMacosArm64
native="$study/build/bin/macosArm64/releaseExecutable/vector-study.kexe"
bash "$study/assembly.sh" "$native"
python3 "$study/hotspot.py" --java "$JAVA_HOME/bin/java"
python3 "$study/study.py" build/vector-results --rounds 12 --count 4096 \
  --startup 2 4 8 32 128 512 1024 2048 --java "$JAVA_HOME/bin/java" --native "$native"
for op in sub mul copy fill; do
  python3 "$study/study.py" "build/vector-$op" --operation "$op" \
    --rounds 12 --count 4096 --java "$JAVA_HOME/bin/java" --native "$native"
done
```

Each round launches fresh processes in a rotating order reversed on the
following round. Each process runs one cold call, four warmups and seven
measured intervals. The [loop study](LOOPS.md) uses 4,096 calls per
interval and 12 processes per mode. The additional operations compare
the default VM, portable loop and platform loops. Every timing and
counter pass must report the same module hash for a given operation.
After timing, each process measures the first call in a second store
using the same module and compiler. A compiled shape must be reused.
The earlier single-operation study used 1,024 calls. Each process
contributes the median of its measured intervals.
The optional `--startup` series measure total backend setup and invocation
time over each requested number of calls, including the first, without
discarding any warmup. Each series starts a fresh process.
For the [long JVM series](LOOP-DATA.md#mixer-startup), repeat with
a new output directory, omit `--native "$native"` and use
`--startup 4096 8192 16384 32768 65536 131072`.
Intervals use a two-sided Student t calculation on log ratios paired by
round. The [driver](study.py) saves process logs, raw intervals, probes and
summaries per target.
