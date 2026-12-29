# Cost of the Kotlin/Native analysis plugin

[Workload and commands](README.md) · [Frozen source and graph identities](inputs/manifest.json) · [Baseline build](../optimizing/results/control/plugin.json)

Use the register VM for a single analysis. For a long-lived Native host
processing graphs like Core, indexed reads are worth testing on the target
inputs. The figures below separate the whole compiler from replays of its
graph. Each replay crosses the Wasm host boundary and checks the reply.

## Full compiler process

Run one IR analysis per `konanc` invocation. The guest runs inside the JVM
compiler. All 48 builds of each library produced the same KLIB digest
including the control without the plugin. Each full host also returned
the same labels as the independent traversal. Both graphs and all 49
source files matched the frozen inputs. The [earlier audit](results/compiler-before-audit.csv)
and [timing build audit](results/compiler-audit.csv) differ only in the
digest of the four new host variants per graph.

The table gives medians in milliseconds over eight fresh processes per
cell. Each span has its own median. Execution includes linking and
cleanup. The extension includes graph extraction, host loading, decoding,
execution and reporting. Plain compilation loads no plugin. Graph collection
loads only the IR extension.

| Mode | Core process | Extension | Execution | WAT process | Extension | Execution |
|---|---:|---:|---:|---:|---:|---:|
| Plain | 11,702 | — | — | 4,809 | — | — |
| Collect | 11,813 | 22 | — | 5,056 | 5 | — |
| Original VM | 11,669 | 737 | 535 | 5,045 | 285 | 194 |
| Current VM | 12,708 | 782 | 594 | 4,298 | 303 | 169 |
| Indexed reads | 12,103 | 763 | 555 | 4,720 | 323 | 210 |
| Reads and writes | 11,524 | 728 | 513 | 4,432 | 258 | 148 |

Compare within rounds. A ratio of median times can even reverse the
direction of a paired estimate. The following changes include compiler
startup and KLIB emission.

| Whole process | Core | WAT |
|---|---:|---:|
| VM vs plain | +7.8% [−0.4, +16.8] | +6.8% [−14.5, +33.4] |
| VM vs original | +4.4% [−13.3, +25.7] | +0.7% [−23.2, +32.0] |
| Reads vs VM | +2.1% [−17.8, +26.8] | −5.8% [−22.4, +14.4] |
| Reads and writes vs VM | −4.8% [−21.2, +15.0] | −3.5% [−23.0, +20.8] |
| Reads and writes vs original | −0.6% [−14.9, +16.1] | −2.9% [−19.7, +17.4] |
| Reads and writes vs reads | −6.8% [−13.4, +0.3] | +2.4% [−6.1, +11.7] |

On WAT, writes reduced the execution span relative to reads by 15.9%
[3.6, 26.6]. The corresponding whole-process interval includes a
slowdown. With both options, retired instructions changed by −0.5% on
Core and −0.4% on WAT against the current VM. Both intervals include
zero. Adding the regular plugin to plain compilation cost 10.1% and
8.0% more instructions. The current extension and host jars total
5,493,961 bytes versus 5,250,027 previously. Add 121,883 bytes for the
separate guest file used with either host. Keep the optional paths off for a single
compiler request.

[96 compiler processes](results/compiler-processes.csv) · [28 comparisons](results/compiler.csv) · [Offline verifier](verify_compiler.py)

## Replaying the held-out graph

Eight independent rounds per host on macOS ARM64, JDK 17 and Kotlin/Native
2.5.0. Adjacent rounds reverse launch order. Changes are geometric means
of paired ratios with approximate 95% intervals. The reference is the same
build with the options disabled. The second interval in the [order
check](results/core-time-impact.csv) pairs adjacent rounds into four blocks.
Both checks include every run, including one delayed process per host.

| Core, warm call | JVM, change in time | Native, change in time | Process instructions, JVM / Native |
|---|---:|---:|---:|
| VM median | 144.1 ms | 379.4 ms | baseline |
| Indexed reads | +1.4% [−16.0, +22.3] | −10.2% [−15.2, −4.8] | −3.9% / −6.9% |
| Reads and writes | −2.5% [−20.3, +19.2] | −21.7% [−34.0, −7.2] | −8.7% / −11.9% |
| Continue in caller | +8.4% [−1.1, +18.8] | −13.8% [−28.8, +4.5] | +1.2% / −1.4% |
| Continue with reads and writes | +4.5% [−11.0, +22.8] | −13.3% [−27.0, +3.1] | −9.9% / −13.5% |
| Terminal exits | +2.7% [−13.6, +21.9] | −8.3% [−26.1, +13.8] | −0.1% / −0.1% |
| Fixed Kotlin AOT | +17.9% [−5.5, +47.1] | +1.4% [−17.2, +24.0] | +9.2% / +12.5% |
| Fixed JVM bytecode | +21.6% [+9.3, +35.3] | — | +9.2% / — |

[All comparisons](results/core-time.csv) · [168 processes](results/core-time-processes.csv) · [15 independent path checks](results/core-time-coverage.csv)

* Against the original build, the VM changed warm time by −17.0%
  [−28.8, −3.2] on JVM and +3.1% [−17.4, +28.7] on Native. Both
  block intervals include zero. Whole-process retired instructions
  changed by −4.4% and +0.6% respectively.
* The Native interval over reversed blocks was [−14.0, −6.1]% for
  reads and [−43.4, +8.3]% with writes. The incremental effect of writes
  was −12.9% [−26.8, +3.6] on Native and −3.8% [−18.3, +13.2] on JVM.
  They saved 5.5% and 5.0% of instructions respectively. No optional mode
  established a first-invocation win over both VM controls.
* [Continuing in the caller](README.md#returning-from-short-calls) made
  the combined path 7.2% slower on JVM and 10.8% slower on Native in the
  point estimates. Both intervals include zero. Keep ordinary dispatch
  and retain the experimental patches only for reproduction.
* The generated paths entered 61,326 times for 551,984 units of work,
  with zero side exits. Nine units per entry do not pay for this boundary.
  Keep both generators off for these sites.
* Chasm took 26.19 ms on JVM and 44.03 ms on Native. V8 medians in the
  two series were 0.56 and 0.46 ms. Both external engines ran the same
  graph without kwasm fuel and snapshot handling. The gap persists even
  with [cheaper locals](LOCAL-SLOTS.md) and guarded access.

## Training graph

On WAT, VM medians were 17.11 ms on JVM and 56.40 ms on Native. Against
the original build, the changes were +0.8% [−18.9, +25.2] and −3.7%
[−13.2, +6.8]. Relative to the new VM, reads changed warm time by −1.3%
[−13.1, +12.1] on JVM and −0.5% [−11.2, +11.4] on Native. Including writes
saved 2.1% and 12.0% of instructions. Warm time changed by −14.9%
[−39.1, +18.9] and −8.5% [−21.4, +6.4]. Neither result establishes a win.

The three compiled sites still averaged nine units per entry. Kotlin AOT
on Native cost 11.3% more time [0.8, 22.9] with a block interval of
[−0.9, +24.9]%. Chasm medians were 2.23 and 6.35 ms. The two V8 medians
were 0.058 and 0.250 ms.

[Comparisons](results/wat-time.csv) · [136 processes](results/wat-time-processes.csv) · [11 path checks](results/wat-time-coverage.csv) · [Order check](results/wat-time-impact.csv)

## How much work survives a new Store?

The [second Store](../src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/RegisterStudy.kt)
uses the same decoded module in a warmed host. It rebuilds guest state and
plans. The first column below includes the original decode. The second
includes building and linking the new Store. Each column gives independent
VM medians in milliseconds over four new processes per host.

| Core | Decode through first reply | New Store through first reply | Next reply |
|---|---:|---:|---:|
| JVM | 2,526 | 350.1 | 117.3 |
| Native | 382.6 | 338.8 | 396.1 |

The first reply in the second Store took 28.7% longer with reads and
writes on JVM [−14.9, +94.7] and 10.5% less on Native [−38.8, +30.8].
None of the optional paths established a reduction in either reply time.
The large gap between the two JVM starts includes host warm-up.

[Comparisons](results/core-phases.csv) · [52 processes](results/core-phases-processes.csv) · [11 path checks](results/core-phases-coverage.csv) · [Order check](results/core-phases-impact.csv)

## Repeated analysis in one Store

In four new paired rounds, the cumulative JVM cost of decoding,
binding and processing 32 Core requests with reads and writes changed
by −21.3% [−32.8, −7.8] against the disabled build. This advantage
appeared at four calls. At 32 the interval against the original build
was [−40.2, +41.3]% and against reads alone [−19.5, +9.5]%. The two
reversed blocks did not establish a saving.

On Native the same comparison against the disabled build gave +1.1%
[−26.3, +38.6] at 32 calls. Reads alone gave −3.9% [−24.4, +22.0] at that
point. The warm replay result is insufficient to predict total request
cost. No mode beat both controls consistently through 32 requests.

[Cumulative times](results/core-life.csv) · [52 processes](results/core-life-processes.csv) · [11 path checks](results/core-life-coverage.csv) · [Warm-up](results/core-life-warmup.csv) · [Break-even tests](results/core-life-crossover.csv)

## Two exports of the same Kotlin/WASI module

The [independent traces](../optimizing/results/indexed-stores.csv) counted
5,736 successful writes on the suite and 2,413 on Echo after warm-up.
These covered 2.90% and 14.31% of paid work respectively on both hosts.
The following paired changes measure warm time with reads and writes
enabled. Negative values mean less elapsed time.

| Export | Host | Versus original VM | Versus disabled build | Versus reads alone |
|---|---|---:|---:|---:|
| Suite | JVM | −17.7% [−39.7, +12.4] | −10.1% [−34.6, +23.4] | +2.0% [−26.5, +41.7] |
| Suite | Native | −19.5% [−27.9, −10.2] | −24.6% [−34.2, −13.5] | −6.4% [−20.3, +9.9] |
| Echo | JVM | −13.9% [−25.4, −0.6] | −1.6% [−20.7, +22.2] | +1.1% [−19.1, +26.4] |
| Echo | Native | −28.7% [−35.8, −20.9] | −17.6% [−31.7, −0.7] | −17.2% [−28.8, −3.8] |

On Native the suite beat both VM controls in reversed blocks. Reads
alone also beat the disabled mode by 19.4% [11.1, 26.9]. On Echo, writing
directly saved another 10.7% of process instructions relative to reads.
Time improved in both launch orders, but the block interval against the
read path included zero [−37.4, +9.4]%. The one delayed Echo process stays
in the data.

On JVM, decode through first reply for the suite cost 19.1% more than
the disabled mode [0.4, 41.3]. Both launch orders showed a loss. The
block interval [−15.3, +67.5]% and comparison to the original build
[−10.9, +21.5]% leave its size uncertain. No cold workload justified an
automatic policy. Keep reads and terminal writes separately selectable
through [Store](../../wasm-core/EXECUTION.md), with both off by default.

[Eight pairs](results/wasi-writes.csv) · [128 processes](results/wasi-writes-processes.csv) · [12 path checks](results/wasi-writes-coverage.csv) · [Order check](results/wasi-writes-impact.csv)
