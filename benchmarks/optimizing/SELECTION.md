# Selecting regions under a byte limit

[Protocol](README.md#selection-and-host-costs) · [Code and profiles](REGIONS.md)

## Calibration

Use the same limit of 32,768 bytes per module for function frequency,
loop entries, closed loops and estimated savings. The [generator](../../wasm-compiler/src/commonMain/kotlin/io/heapy/kwasm/compiler/KotlinGenerator.kt)
charges the length of the emitted ASCII function bodies, including child
code. Registry wrappers and platform linking fall outside this budget.
Select each site at most once and attribute inlined work to its caller.
Charge a single dispatch cost per nonempty portfolio per invocation,
preparation once and binding per store. The one-call and 32-call choices
include setup. The [candidate list](results/prices/candidates.csv) gives
body sizes, setup costs and exclusive trial features. [Guard outcomes](results/prices/guards.csv)
include the four failed reads in the suite.

Each host supplied 27 observations. Each of CoreMark and linked
Kotlin/WASI contributed 12 singleton loops and one combined observation.
Scrolling had one eligible loop. Two processes reversed mask order and
alternated VM and candidate within each of six pairs per mask. Check
the [648 raw pairs](results/prices/pairs.csv) and [fitted savings](results/prices/fitted.csv).
These are calibration timings with entry checks. The independent replays
use separate coverage runs. The 12 timings for one mask share two
processes and cannot support a 12-process confidence interval.

### Can a price learned in one process predict the next?

The [absolute fit](results/prices/prices.csv) estimated a Native dispatch
charge of 35.14 ms per invocation. It predicted a 35.44 ms loss on
scrolling, where the VM median was 0.41 ms and the measured loss was
0.19 ms. The shared intercept absorbed errors from much longer workloads.
The median VM time per CoreMark observation was 582 ms on Native, with
individual values from 274 to 3,383 ms. The [split fits](results/prices/sensitivity.csv)
also disagree on which Kotlin loops to select.

Fit each process by itself and predict the other process's median saving
for the same mask. Divide the absolute error by that other process's VM
median. The table gives the median of those percentages over 54 predictions
per host. Each mask contributes twice. The [source rows](results/prices/validation.csv)
also give times for each prediction.

| Predictor | JVM | Native |
|---|---:|---:|
| Assume zero saving | 9.94% | 11.52% |
| Previous process's measured saving | 23.82% | 13.86% |
| Absolute fit | 13.21% | 17.11% |
| Omit the fixed dispatch charge and refit | 13.21% | 8.17% |
| Minimize squared relative error | 13.00% | 8.51% |

Weighting each residual by the reciprocal VM time before squaring
reduces the Native mean error from 558.26% to 11.97%. Removing the
intercept alone leaves a mean of 14.81% and misses both short scrolling
observations by 64% on average. Keep the weighted fit as a separate
experiment using the same measurements. No fit beats predicting zero
on JVM here. Only two processes contribute to these checks, and they
share the same training inputs.

### Does a better search change the decision?

[Enumerating all feasible masks](results/prices/bounds.csv) under the same
32,768-byte limit gave 1,871 alternatives on CoreMark, 816 on Kotlin/WASI
and two on scrolling. This includes staying in the VM. The search forbids
overlapping sites and charges shared preparation and dispatch once.

The greedy selector matched the best **predicted** saving in 17 of 18
comparisons. The exception was the Native absolute fit on Kotlin/WASI.
Mask 25 improved the forecast over mask 1577 by 2.32 ms across 32 calls,
using 31,965 instead of 24,803 bytes. This is a bound under the fitted
prices. No timed trial used mask 25. Keep exhaustive search offline and
address uncertainty in the costs and workload first.

## Work on held-out inputs

[Separate metered runs](results/prices/coverage.csv) verified 33 distinct
host, input and mask combinations. Thirty are common to both calibration
and muted builds. Every shared site, entry, exit reason and fuel charge
agreed. The weighted fit added one CoreMark mask on JVM and one Kotlin
mask on two Native inputs. A mask is local to the exact candidate list
and guest hash. The two CoreMark cases use the same metered check.

| Learned choice for 32 calls | Training entries / exits | Training work | Held-out entries / exits | Held-out work |
|---|---:|---:|---:|---:|
| JVM Kotlin, absolute fit | 31,424 / 31,290 | 1,773,093 | 44 / 32 | 904 |
| Native Kotlin, absolute fit | 31,974 / 31,888 | 1,783,632 | 158 / 140 | 3,308 |
| Native Kotlin, weighted | 31,699 / 31,661 | 1,780,227 | 120 / 112 | 2,888 |
| Scroll, frequency or entries | 612 / 595 | 9,163 | 0 / 0 | 0 |

Echo calls into the same Kotlin/WASI module. The JVM choice covers 34.5%
of the training work and 0.21% on Echo. The scroll selection remains
installed for the compiler export in the same guest and receives no
calls. The same hash protects correctness, but a hash match alone gives
little information about how often an export will use the code.

[Holding prices and selections fixed](results/prices/repriced.csv) isolates
the change in work. Applying the JVM model to the observed Echo entries,
exits and charges reduces the mask 17 forecast from 5.18 ms to 4 µs saved
per warm call. Its estimated break-even point moves from 13 to 16,254
calls. With Native weighted pricing, mask 41 moves from 18.12 ms to
14.64 µs, changing the estimate from one to 1,229 calls. The absolute
Native model predicts a loss even on an unused mask because it charges
the same 35.14 ms per invocation. These are diagnostics after replay.
The economic comparison uses the predictions made on the original input.

### First invocation

[Tracing before warmup](results/prices/first/coverage.csv) separated guest
initialization from changes of input. The first call matched the hash,
source work, compiled work, entries and exits in all 40 metered processes
for each of the throughput and reuse experiments. Seven CoreMark
measurements used the same work with fuel accounting.

| Export | First source work | Second source work | Example selected work, first → second |
|---|---:|---:|---:|
| Kotlin/WASI | 5,306,585 | 5,141,680 | JVM savings 1,773,319 → 1,773,093 |
| Echo | 442,768 | 438,408 | Native weighted 2,888 → 2,888 |
| WAT compilation | 1,608,280 | 522,533 | Scroll frequency 0 → 0 |

Only 10 of the 60 [fixed-price estimates](results/prices/phases.csv)
changed. The largest adjustment was 62.8 µs per first invocation on
Native Kotlin. On the JVM, accounting for the different first call
changed the savings estimate for mask 17 by 1 µs on Kotlin and zero on
Echo. The large shift between the two exports persists. WAT compilation
used three times as much fuel on entry but still missed the selected
scroll region entirely. These estimates isolate work counts and exclude
the separate cost of installing code.

## Separating host costs

The [fixed-coverage check](results/fixed.csv) changes the implementation
of exactly three regions per input. Kotlin AOT and JVM bytecode match the
register VM's [per-region counts](results/fixed-sites.csv) for entries,
paid work and exits. Kotlin AOT on Native has the same counts. There are
no side exits in the six selected regions. Every unselected register region
retains its own work and entry count. One invocation after warm-up gave
these totals.

| Guest | Source units | Register units before | Moved to compiled | Entries | % of guest |
|---|---:|---:|---:|---:|---:|
| CoreMark | 79,965,131 | 73,993,679 | 51,166,200 | 103,000 | 63.99 |
| Kotlin/WASI | 5,141,680 | 627,512 | 561,525 | 64,011 | 10.92 |

Kotlin/WASI moves 89.5% of register work but only about one ninth of
the guest. Its mean compiled entry covers 8.8 units, compared with 497
on CoreMark. This limits the time available to amortize a call on this
particular set of regions.

Two more controls retain register execution throughout. Folding the
body ordinal into the bounded page table reduced the number of Kotlin
bodies in the secondary map from 3,293 to 177 out of 4,043 planned
bodies. All 125 CoreMark bodies already fit. Decoding the five dispatch
fields before execution increased register code from 8,132 to 20,792
bytes on CoreMark and 2,704 to 7,164 on Kotlin/WASI. Site metadata stayed
at 5,024 and 1,784 bytes respectively. These byte counts exclude the
guest and compiled code. The [expanded control](decoded.patch) passed
556 JVM and 543 macOS ARM64 Core tests with validated stack checks.

[Fixed-site allocation](results/fixed-allocations.csv) on the same hosts
retained all [140 probes](results/fixed-allocation-processes.csv). The VM,
folded lookup and both generators matched at 14,472 JVM bytes for CoreMark
and 792,296 for Kotlin/WASI. Native CoreMark used 29,889 managed objects in
all three modes. Native Kotlin/WASI used 100,696 in both VM controls and
116,146 with Kotlin AOT, despite zero side exits. These counts describe the
frozen comparison before the separate change to local initialization.

### Linked size at fixed sites

The [isolated builds](results/registry-sizes.csv) cover the same three sites
per guest as the bytecode generator. The plugin uses its held-out Core graph.
Each JVM class column counts bytes before HotSpot compiles the methods.
The last two columns include the registry and other changes to the host.

| Guest | Raw JVM bytecode | Kotlin JVM classes | JVM package Δ | Native package Δ |
|---|---:|---:|---:|---:|
| CoreMark | 13,584 | 36,072 | 36,204 | 95,568 |
| Kotlin/WASI | 2,250 | 15,669 | 15,797 | 61,776 |
| Compiler plugin | 2,082 | 14,936 | 15,068 | 45,072 |

JVM bytecode is more compact at every fixed set. A host generating it
on demand must also carry the [compiler and ASM](../module-study/MODULES.md#cost-of-the-platform-generators).
Compare [package sizes](REGIONS.md#size-after-linking) separately from the
cost of loading and invoking those methods.

### CPU profiles at fixed sites

[First-export probes](results/fixed-samples.csv) on Kotlin give 64,309
entries and 564,186 paid. Another entry precedes the first export. Comparing
the cumulative 64,310 to a warmed invocation would confound installation
and guest initialization with the choice of generator.

We recorded 16 s of main-thread samples inside each warmed batch. Other
work on this machine was substantial. Treat these profiles as a guide to
where to measure. Batch durations and differences in sample counts are
unsuitable for comparing speeds.

* [JVM](results/fixed-lines.csv) CoreMark in VM mode spent 107/333 samples in
  numeric work, 41 in register branches and 41 in register memory access.
  With fixed bytecode, 19/257 samples landed in generated bodies and 17
  in compiled frame or binding code. Classifying hidden class owners
  before their callers matters. All 19 would otherwise land at the boundary.
* On Kotlin/WASI, control dispatch, stack operations, guest calls and
  reference operations accounted for 208/343 VM samples and 132/252
  with fixed bytecode. Both generators entered on every expected call,
  yet neither captured a body sample on these small regions. No samples
  singled out register decoding or checkpoint polls either. Attribution
  to a nearby branch or an inlined caller is possible. Use the paired
  controls for the cost of each change.
* [Native](results/fixed-methods.csv) CoreMark `runLeaf` fell from 18.6% to
  5.7% of leaf samples with fixed AOT. On Kotlin/WASI `pushGuestCall` had
  4.9% in VM and 5.2% with AOT, `copySlot` 3.6% and 4.4%. This points to
  repeated transfers through the stack even after moving 89.5% of the
  register work into compiled functions.
