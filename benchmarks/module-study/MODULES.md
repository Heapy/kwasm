# Module compilation on JVM and Kotlin/Native

**Keep the register VM as the default.** Choose a guest, an input and a
deployment target before enabling [Kotlin AOT](../../wasm-gradle-plugin/README.md#kotlin-aot)
or [on-demand compilation](../../wasm-compiler/README.md#platform-code).
A hot call site can be a poor candidate if each invocation returns to
the dispatcher after a few instructions.

[Deployment by target](#deployment-by-target) · [Reproduce the study](README.md) ·
[Raw medians and paired changes](results/) ·
[Fixed vector kernels](../vector-study/LOOPS.md)

## One guest per package

The [delivery tables](results/DELIVERY.md) join 84 independently built
packages to 108 execution choices. The fixed-kernel switch uses the same
executable as the VM. Compilation, layout and scrolling use the same
Kotlin/Wasm guest. Each mode had four build trials, eight fresh timing processes per export
and a separate fuel trace. The two mid-loop cases used another 144 receiver processes. Reuse starts from a cold process with no warmup.
See [individual observations and intervals](README.md#combined-reports).

### Application workloads

These are the eight-pair changes for Kotlin AOT against the register VM
in the single-guest builds on macOS ARM64. Each time is a complete warm
invocation except for CLI, where it is launch to exit. Instructions
cover the entire process. Values in brackets are pointwise 95% intervals.
The UI cases check 119 placements and an order-sensitive hash of all
five arguments. The region study additionally checks each placement.

| Guest | Entries / exits | JVM time Δ % | Native time Δ % | JVM / Native instructions Δ % |
|---|---:|---:|---:|---:|
| Linked Kotlin/WASI | 183,728 / 53,337 | +16.0 [+11.7, +20.5] | +23.7 [−12.9, +75.6] | +10.6 / +24.5 |
| WAT compilation | 17,221 / 1,004 | +17.5 [−21.5, +75.7] | +5.9 [−19.7, +39.6] | +6.7 / +10.2 |
| Layout | 0 / 0 | +5.4 [−3.9, +15.5] | +4.7 [+0.3, +9.3] | +1.8 / +4.7 |
| Scrolling | 476 / 0 | +22.5 [−5.9, +59.4] | +47.7 [+2.8, +112.0] | +14.1 / +37.6 |
| CLI | 1,435 / 331 | +5.3 [+2.7, +8.0] | +1.4 [−3.6, +6.7] | +7.2 / +2.4 |

Keep these workloads on the VM when choosing among the module generators.
For Kotlin/WASI, packaging 548 functions added 1,927,549 bytes on JVM
and 2,960,992 bytes on Native to cover 16.61% of the work. On scrolling,
476 short calls completed normally and covered 57.46%, yet both package
experiments showed a Native slowdown. Even zero exits can be costly.
The CLI binary grew by 187,236 and 276,784 bytes respectively. Its JVM
process here includes the study harness and `-Xbatch`. Use the
[standalone command](../../README.md#run-a-kotlin-script-as-a-wasi-command)
for deployment. The follow-up [region study](../optimizing/REGIONS.md)
measures guarded reads, procedure calls and reentry separately.

### Counting calls from a cold host

For linked Kotlin/WASI, a fresh JVM executing Kotlin AOT finished the
first call 1.1% earlier [0.1, 2.1], then cost **5.4% more** [4.4, 6.5]
by call 32. Native cost 18.0% [16.1, 19.9] more on the first call and
23.9% [23.5, 24.3] more by call 32. Scrolling for 16,384 frames including
setup cost 25.4% [12.8, 39.4] more on JVM and 41.6% [40.5, 42.8] more
on Native. Through 128 WAT compilations there was no sustained win on
either host. Do not select module compilation from the first JVM call.

The [lifetime traces](results/lifetime-processes.csv) show why work in
the selected tier matters even when the time intervals exclude zero.
Enabling kernels on the JVM changed decode time for the C mixer by
−16.7% [−21.9, −11.2] and Fibonacci by −23.3% [−28.2, −18.1]. This
phase ends before installation. Both used the same VM binary as their
controls and neither entered a kernel. The time for all calls after
the first changed by +0.24% [−0.69, +1.18] and +0.04% [−1.97, +2.10]
respectively. Keep these observations as controls and exclude them
from the reuse recommendations.

### How long the host needs to live

[Cumulative comparisons](results/crossover.csv) start from a cold
process. Each number is the first tested call count whose 95% upper time
bound against VM stayed below zero through the last observation. A dash
means that did not happen within the measured range. The second column
of counts also requires an advantage after pairing adjacent reversed
rounds. The third repeats that stricter check from link time, retaining
installation and all subsequent work. The last column uses a separate
four-round run in a larger package with the ordinary time interval.
Rows marked n/a had no corresponding reuse series in that package.
Each experiment has its own control. The JVM used `-Xbatch`.

| Host and mode | From decode | Also by block | By block from link | Other package |
|---|---:|---:|---:|---:|
| JVM SIMD kernel | 16 | 512 | 1,024 | n/a |
| JVM scalar Kotlin | 1 | 1 | 1 | 512 |
| JVM scalar class | 1 | 1 | 32 | 512 |
| JVM scalar hidden class | 512 | 512 | 512 | 1,024 |
| JVM audio hidden class | 256 | 512 | 512 | n/a |
| JVM state, bound globals | 1 | 1 | 8 | n/a |
| JVM state hidden class | 512 | 512 | 1,024 | 16,384 |
| JVM suspend Kotlin | 2,048 | 2,048 | 4,096 | 32,768 |
| JVM suspend hidden class | 16,384 | 16,384 | 32,768 | — |
| JVM CoreMark isolated Kotlin loops | 32 | 32 | 32 | — |
| JVM CoreMark hidden classes | 16 | 32 | 32 | — |
| JVM CoreMark closed hidden classes | 16 | 16 | 16 | — |
| JVM procedures with module passes | 1 | 1 | 1 | 1 |
| Native SIMD kernel | 1 | 2 | 1 | n/a |
| Native scalar C | 1 | 1 | 1 | 4 |
| Native scalar patch | 2 | 2 | 2 | 32 |
| Native scalar Clang | 4,096 | 4,096 | 4,096 | 2,048 |
| Native suspend C | 1 | 1 | 1 | — |
| Native suspend patch | 4 | 4 | 4 | 4,096 |
| Native suspend Clang | 8,192 | 8,192 | 8,192 | — |
| Native audio Clang | 2,048 | 2,048 | 2,048 | n/a |
| Native procedures with module passes | 1 | 1 | 1 | 8 |

The last observation is at 64 calls on CoreMark, 512 for procedures,
16,384 on SIMD and other Native cases, and 32,768 for the remaining
JVM cases. A threshold only at that point has no
later confirmation. One call here can include a long loop. These counts
do not predict a suitable number of backedges for JIT installation.
The [build calculation](results/DELIVERY.md#including-the-host-build)
also charges a clean build or an edit.

On the JVM a scalar hidden class incurred up to 5.45 ms of mean excess
time at a measured count. That cost reached 46.55 ms on the suspendable
loop. On Native the biggest corresponding losses for on-demand Clang
were 257 and 225 ms. Patching used a fixed stencil and avoided the
compiler process. It supported the scalar and suspend fixtures only.
In the single-guest builds after 16,384 calls it saved 97.3% [97.2, 97.3]
and 23.1% [22.5, 23.6] respectively compared to VM. Static C saved
97.3% [97.3, 97.3] and 24.1% [23.2, 24.9]. Prefer a static loop if
its identity and target are fixed. Use patching explicitly for a known
stencil loaded at runtime on supported desktops. A threshold measured
on a bare loop does not justify arming arbitrary loops in all modules.

### Generator selection

* The fixed kernel covered 99.97% of the SIMD fixture. It cut warm time
  by 93.9% [92.5, 95.1] on JVM and 95.2% [94.2, 96.0] on Native. Neither
  the kernel nor Kotlin AOT executed any of the independently compiled
  C mixer. Keep the kernel opt-in for code matching its shape.
* On the procedure loop a compiled module made one entry and no exits,
  saving 95.3% [95.2, 95.4] on JVM and 95.8% [95.6, 96.1] on Native.
  Baseline Kotlin AOT made 32,769 entries and 16,384 exits, costing
  14.7% [13.6, 15.9] and 27.8% [23.4, 32.5] more than the VM. Both
  full-module wins and both binding wins repeat in the larger packages.
  For recursive Fibonacci, Kotlin AOT took 22.7× and 34.1× the VM time.
  Require a demonstrated reduction in dispatch and total time before
  compiling a call-heavy module.
* On JVM, both static emitters saved over 83% on hot scalar and audio
  calls against the VM. The direct class was smaller. Against Kotlin with the normal
  optimization passes it took 9.7% [8.8, 10.7] more time on scalar and 10.8%
  [9.5, 12.1] more on audio than Kotlin AOT. The earlier comparison
  [with matched passes](#comparing-generators) could not distinguish the
  emitters. Use Kotlin when it can keep the arithmetic in one region.
  Consider class files when class size or build integration matters.
* Native C beat Kotlin AOT on the scalar and arithmetic audio fixtures
  by 90.9% [90.4, 91.3] and 91.1% [90.9, 91.3]. Both advantages also
  appeared in the matrix. LLVM IR retired essentially the same number
  of instructions. Ship C for these measured shapes when static code
  is appropriate. Keep the alternative lowering for validation.

### Paying for a build

[Sessions per build](results/DELIVERY.md#including-the-host-build) compares
two time budgets on the same host. A session starts at decode and repeats
one export. The edit changes the guest's identity without changing the
export. The table below charges the upper bounds of the build delta and
the session delta separately. The two bounds do not give a joint
confidence limit. They exclude delivery and startup outside the runner.

| Host and mode | Calls per session | Mean time saved per session, ms | Sessions per clean build | Per guest edit |
|---|---:|---:|---:|---:|
| JVM scalar Kotlin | 32,768 | 3,195 | 5 | 3 |
| JVM procedures with module passes | 512 | 976 | 29 | 16 |
| JVM isolated CoreMark loops | 64 | 1,077 | 18 | 30 |
| Native scalar C | 16,384 | 2,542 | 28 | 45 |
| Native suspend C | 16,384 | 641 | 1 | 139 |
| Native procedures with module passes | 512 | 2,254 | 43 | 207 |

The [build samples](results/build-pairs.csv) are noisy, particularly for
Native linking. A small clean delta can coincide with a large edit cost
because the edited VM host can keep its executable. On linked Kotlin/WASI,
32 invocations with Kotlin AOT added 259 ms [210, 308] on JVM and 925 ms
[912, 938] on Native before charging either build. For UI, CLI and WAT, none of the longest sessions gave a time saving
with the entire interval below zero on either host. Prefer VM delivery for those programs.

### Resuming a service

The [server cases](results/DELIVERY.md#recovery) isolate the decision
to install code on a new receiver. On JVM, Kotlin AOT changed recovery
of `suspend` by −8.8% [−14.2, −3.2] cold and −67.9% [−72.6, −62.3] in
a second store. Only the reused benefit repeated in both packages.
A hidden class cost +9.3% [+2.6, +16.5] cold and saved 54.0% [50.5, 57.2]
on reuse. Native patching cost +20.4% [+11.5, +30.0] cold and saved
42.3% [36.6, 47.5] on reuse. Clang took 245 ms for cold recovery on
a 0.196 ms VM path. Do not start it on a restore request.

Binding globals in the Native `state` case changed hot time by
−14.9% [−15.2, −14.7] against the VM. Without that pass the change
was +40.3% [+38.4, +42.2] at the same 99.88% coverage. Recovery with
bound globals saved 14.6% [7.0, 21.6] cold and 37.2% [31.4, 42.4] on
reuse in this package. Restore through the VM unless the receiver already
has code whose guards apply to the restored instance.

## Coverage and exits

The [original survey](results/survey.csv) scanned every syntactic loop, even
inside functions that the whole-function compiler declined. The scalar
filter and suspendable loop matched all the integer generators. The
arithmetic mixer also matched C and LLVM IR. The two desktop machine
templates recognize a narrower set of operations and memory offsets.

| Guest | Kotlin functions | JVM functions | Loops | Closed Kotlin loops | JVM loops |
|---|---:|---:|---:|---:|---:|
| CoreMark | 11/15 | 12/15 | 68 | 44 | 50 |
| Compiler and UI | 137/4,368 | 137/4,368 | 617 | 0 | 0 |
| Linked Kotlin/WASI tests | 548/9,369 | 548/9,369 | 670 | 0 | 0 |
| Kotlin CLI | 58/628 | 58/628 | 37 | 0 | 0 |

All three Native platform generators declined every loop in these four
guests. The compiled C SIMD mixer also had no eligible loop. Unsupported
value types, control flow and calls limit the integer subset.

After [loop paths through `try_table`](../../wasm-compiler/src/commonMain/kotlin/io/heapy/kwasm/compiler/LoopSites.kt)
became available, the [same survey](results/survey-try.csv) admitted
two JVM loops out of 617 for the unchanged compiler and UI binary.
Withholding just those paths [in a control build](skip-try.patch)
restored the entire original table byte for byte. The compiler export
never requested either loop. Scrolling requested both with a combined
566 entries, 550 exits and 8,596 of 24,024 source instructions per
fresh store. Neither loop qualifies as a closed region. The [linked
caller study](../optimizing/REGIONS.md#calls-exits-and-reentry) tests
whether retaining the child call changes that result.

The CoreMark run charged 79,965,131 source instructions. The same loop
locations have very different transition costs depending on how much
code the generator admits. The on-demand versions below attempt each
loop after eight paid backedges. Each run starts with an empty cache.

| CoreMark policy | Paid outside VM | Entries | Exits | Cached class bytes |
|---|---:|---:|---:|---:|
| Direct JVM classes | 76.7% | 295,237 | 140,607 | — |
| Kotlin functions with closed loops | 31.9% | 102,402 | 0 | — |
| Isolated Kotlin loops | 50.7% | 14,235 | 301 | — |
| Hidden JVM classes | 53.7% | 130,252 | 115,065 | 82,859 |
| Hidden classes restricted to closed loops | 50.7% | 14,293 | 306 | 74,432 |

`closed` admits a whole function containing a loop only if its calls
resolve to guarded specializations or inlined leaves. `inner` applies
the same filter separately at each loop. `jit-closed` requires a region
with no calls back to the dispatcher. It compiled 39 classes. The
unrestricted JIT compiled 44. Both still check signal, fuel and memory
boundaries. On recursive Fibonacci, direct classes executed 25,579,098
of 28,271,634 instructions and made 2,692,536 exits.

In the [single-guest JVM builds](results/lifetime.csv), the general JIT
cost 22.7% [15.7, 30.1] extra on the first CoreMark call and saved
18.9% [16.6, 21.1] over 64. The closed-loop rule cost 15.1% [13.3, 17.0]
extra on entry and saved 18.4% [17.9, 19.0] by call 64. Compared directly
with the general JIT it saved 6.2% [0.7, 11.4] on the first call. By
call 64 the difference was +0.6% [−1.8, +3.0]. The larger package
did not establish a sustained advantage for either rule through 64
calls. Keep both experimental. Reducing exits from 115,065 to 306
does not by itself warrant another generator. Whole-function JVM
classes spent 63.2% [55.2, 71.6] more time than VM over 64 calls despite
the highest coverage.

On Native the isolated-loop rule cost 22.5% [21.3, 23.7] extra across
64 CoreMark calls. Even the full Kotlin generator's marginal warm benefit
of 7.04% [0.05, 13.55] was uncertain in the larger package. Its cumulative
change over 64 calls was −6.4% [−12.9, +0.5] in the single-guest build.
Keep CoreMark on the VM by default on both hosts.

The [first comparison](results/calls.csv) (`initial`) also gave 2,692,536
exits with Kotlin AOT on Fibonacci. Despite 90.5% coverage, retired
instructions rose by a factor of 12.4 on JVM and 30.4 on Native. By
contrast the arithmetic mixer and scalar filter ran entirely in one
compiled entry each. The fixed SIMD loop covered 99.97% of the other
audio guest in one entry. Integer AOT covered none of it.

### Loop passes

The `ablation` group disables one pass at a time relative to optimized
Kotlin. Changes below are in retired instructions for the full process,
including setup and warmup. The range proof uses the induction variable,
so removing induction also loses proofs that rely on it.

| Disabled pass | JVM filter | JVM arithmetic | Native filter | Native arithmetic |
|---|---:|---:|---:|---:|
| Induction | +6.0% | +12.6% | +1.3% | +13.3% |
| Invariant hoisting | −0.1% | −0.1% | +0.1% | +0.02% |
| Bounds check elimination | +10.2% | +10.9% | +11.2% | +18.8% |

The induction and range intervals exclude zero for all four columns.
For example, removing the range proof on Native arithmetic cost 18.8%
[18.6, 19.1]. The elapsed-time intervals on both loops include zero.
The mutable-global loop saw no consistent benefit across targets.

### Calls and bindings

The [procedure loop](../src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/RegisterStudy.kt)
makes one direct and one indirect call per iteration. Guarded inlining
reduced 16,384 exits to zero. The full module passes reduced warm time
versus the VM by 94% [59, 99] on JVM and 95% [90, 97] on Native.
Disabling a pass gives the following changes versus the full set in
the [paired comparisons](results/relative.csv) (`passes`).

| Disabled pass | Exits | JVM instructions | Native instructions |
|---|---:|---:|---:|
| Inlining | 16,384 | 14.7× | 28.1× |
| Table specialization | 8,192 | 7.8× | 15.2× |
| Constant folding | 0 | +13.9% | +40.3% |
| Redundant check removal | 0 | +1.6% | +1.5% |
| Dead function removal | 0 | +0.02% | −0.06% |

Omitting dead function removal grew this fixture's source from 7,462 to
10,056 bytes by retaining two unreachable functions. It made no clear
difference to throughput. The elapsed-time intervals also included zero
for constant folding and redundant check removal.

On `binding`, verifying that the current import was a
`HostImport.constantI32` removed all 8,192 import exits. Warm time fell by 93% [84, 97] on JVM
and 98% [97, 99] on Native versus the VM. Disabling import specialization
restored those exits. An ordinary placement callback must still run,
even when its return value is predictable.

Comparing the same [single-guest packages](results/builds.csv) with and
without these module passes gives the following cost. Code is guest-specific
class or linked text in bytes. Package Δ compares complete deliverables.
The last column reports the paired change in edit time with a 95% interval.

| Guest | Host | Kotlin → module code | Package Δ (B) | Edit change (%) |
|---|---|---:|---:|---:|
| procedures | JVM | 16,756 → 11,649 | −5,064 | −32.2 [−55.2, +2.5] |
| procedures | Native | 3,908 → 3,212 | −1,648 | +18.7 [−6.3, +50.3] |
| binding | JVM | 5,189 → 5,458 | +312 | −7.2 [−48.5, +67.4] |
| binding | Native | 1,248 → 1,592 | 0 | +40.4 [−23.0, +155.9] |

The import guard adds code. On Native the linked image absorbed the growth
without increasing the package. All four clean and all four edit intervals
include zero. Keep the passes for callers that remove enough transitions
to recover their setup cost. These builds give no reason to enable them
to speed up compilation.

### Profile selection

The [trainer](train.py) collected the same 1,196 function records on
JVM and Native. Training used compiler seed 314159, viewport 1184,
offset 97 and fractional scroll 112. Timing used 8675309, 1200, 187 and
192 respectively. A layout call makes 119 placements into the host.
With a 16 KiB method budget the profile changed the number of selected
Kotlin bodies from 10 to 19. With the module passes enabled it changed
from 10 to 16. The closed-loop filter still selected zero. The budget
excludes registration and source boilerplate.

On the held-out compiler input, coverage rose from 0.45% to 7.81%.
Plain Kotlin AOT entered compiled code 1,402 times and the profiled build
16,009 times. Warm changes versus unprofiled Kotlin were −7.6%
[−35.9, +33.2] on JVM and +2.0% [−17.3, +25.8] on Native. Layout
entered neither build. Scroll reached 57.46% coverage with the profile,
up from zero, but required 476 entries. Native scroll took 29.9%
[11.3, 51.7] longer. Retired instructions increased by 11.7% on JVM
and 31.3% on Native. Repeating the comparison with the module passes
still made Native scroll slower by 39.4% [15.2, 68.6].
Keep profile-guided selection opt-in. Ranking by frequency alone
overvalues short functions.

### Comparing generators

The four-pair JVM matrix isolates the emitter using `baseline` Kotlin
and direct `.class` files. Both disable the three [loop passes](#loop-passes)
and module transformations. They paid identical source work and recorded
identical entries and exits in every comparison. The first call includes
decode, link and execution. Intervals are [paired changes](results/relative.csv)
in percent against baseline Kotlin.

| Input | Paid / entries / exits | Direct class first | Direct class warm |
|---|---:|---:|---:|
| Scalar | 163,842 / 1 / 0 | +44.5 [−3.3, +115.8] | +3.8 [−24.5, +42.7] |
| Suspend | 51,388 / 3 / 3 | −17.9 [−65.0, +92.8] | −25.0 [−63.9, +55.5] |
| State | 39,109 / 3 / 3 | −4.0 [−37.3, +47.1] | +17.9 [−39.1, +128.0] |
| Audio | 114,691 / 1 / 0 | +66.3 [−8.3, +201.6] | −0.8 [−23.3, +28.3] |

No speed advantage is established here. Keep a single [ASM emitter](../../wasm-compiler/src/jvmMain/kotlin/io/heapy/kwasm/compiler/JvmGenerator.kt).
The build packages its class bytes. The JIT passes bytes from the same
emitter to `defineHiddenClass`. Only the latter needs the compiler and ASM
at execution time. Region selection differs. For example, on scalar, the
JIT compiled the loop after entry, paying 163,680 source units there.
Its whole process retired 5.1% [4.8, 5.4] more instructions than the
static class and its warm call took 37.2% [2.7, 83.3] longer. This
comparison includes the cost of switching tiers.

### Native code

On macOS ARM64, C and LLVM IR produced byte-identical arithmetic
(144 bytes) and scalar filter (172 bytes) functions. The suspendable
functions both occupied 160 bytes and differed in nine instruction
words. These are spans between adjacent text symbols in the same
release executable, including alignment. The platform compilers use
the same Clang installation, loop guards and Kotlin/Native call boundary.

In the same four-round design the C path reduced warm time against
Kotlin by 96.3% [91.2, 98.4] for scalar and 91.9% [87.6, 94.8] for
audio. The reduction was 15.9% [4.5, 25.8] for suspend. Against C, LLVM IR
changed warm time by −22.5% [−58.3, +43.9], −2.8% [−56.2, +115.6] and
+25.6% [−6.1, +68.1] respectively. All three retired-instruction intervals
against C also span zero. Prefer [C](../../wasm-compiler/src/commonMain/kotlin/io/heapy/kwasm/compiler/CSource.kt)
for a supported static loop. It uses the same source emitter for desktop
Clang. Keep [LLVM IR](../../wasm-compiler/src/commonMain/kotlin/io/heapy/kwasm/compiler/LlvmSource.kt)
as an independent arithmetic and lowering check. Both share counted-loop
selection, registry ordering, frame layout and ABI tests. A second default
would require maintaining LLVM pointer syntax and alignment rules for
every target. Neither backend covers arbitrary guest functions. See also
[package and build costs](#cost-of-the-platform-generators) and [iOS link checks](#portability-checks).

### Linux generator comparison

Eight fresh paired processes per policy ran the same two modules on the
two-vCPU ARM64 Linux VM. Times are median microseconds per export. First
includes decoding, linking, code preparation on demand and execution.
The suspension workload also resumes the captured state. The independent
[lifetime trials](results/lifetime.csv) count cumulative time from decode.
The threshold is the first tested call count with an upper paired 95%
bound below the VM for that point and every later point through 16,384.
Host build time and process launch are excluded.

| Policy | Scalar first | Warm | Threshold | Suspend first | Warm | Threshold |
|---|---:|---:|---:|---:|---:|---:|
| Register VM | 581.6 | 308.7 | — | 407.7 | 126.5 | — |
| Kotlin | 290.1 | 71.8 | 1 | 297.4 | 81.2 | 1 |
| Static C | 216.6 | 6.4 | 1 | 197.9 | 58.4 | 1 |
| Static LLVM IR | 219.3 | 6.4 | 1 | 229.0 | 58.0 | 1 |
| Runtime Clang | 32,868.0 | 6.4 | 256 | 30,619.7 | 60.9 | 1,024 |
| Copy and patch | 303.8 | 4.9 | 1 | 351.7 | 60.7 | 4 |

Static C and LLVM IR both cut scalar warm time by 97.9% relative to the VM.
Against Kotlin AOT, static C saved 91.0% [90.7, 91.3] on the scalar loop
and 28.1% [26.8, 29.4] on suspension. The two native emitters use the same
guard and call boundary. After 16,384 calls the cumulative LLVM IR change
against C was +0.85% [−1.1, +2.8] and +0.69% [−0.3, +1.7] respectively.

The [same-round comparisons](results/relative.csv) change the decision
when static code is available. The patcher beat the VM from one scalar
call but initially cost 72% [35, 120] more than C. It took 256 calls
before all remaining pointwise intervals favored patching over C. By
16,384 it saved 23.2% [21.8, 24.6]. With suspension, patching cost 7.7%
[2.2, 13.5] more than C at that point. Prefer a static build for short
jobs and fixed suspension loops.

For dynamic input the patcher retained 4,096 bytes of code cache versus
69,584 with Clang. It still saved 45.3% [42.1, 48.2] against Clang across
16,384 scalar calls. For suspension the interval overlapped zero from
4,096 calls. Neither dynamic backend covers general guest functions.
Keep both as explicit desktop experiments. A command invocation cannot
amortize a compiler process over subsequent independent commands. The
emulated x64 rows exercise the same paths and crossover calculation
without establishing a deployment threshold for x64 hardware.

### Allocation check

The [allocation trials](results/allocations.csv) varied the number of
iterations per export from 1 to 16 to 8,192. All scalar policies had the
same median at all three lengths, 1,027 current-thread bytes per call on
JVM and 29.06 managed objects per call on Native. For the procedure loop,
the VM, ordinary Kotlin AOT and the module passes all measured 1,024
bytes and 28.5 objects respectively. These batch averages include
export dispatch. No increase with loop length was visible. The probes
exclude initial code generation and unmanaged memory.

## Kotlin generation and build cost

The [build pairs](results/builds.csv) use the identical unedited guest for
the first build and append one valid empty custom section for the second.
The edit changes the artifact identity without changing executable Wasm.
The table reports median seconds over four independent pairs on each host.
Clean and edit columns show VM → Kotlin AOT. Emit measures the generator
inside its JVM and is already included in the clean time.

| Input | Bodies | Emitted bytes | JVM emit | JVM clean | JVM edit | Native emit | Native clean | Native edit |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| SIMD audio | 0 | 1,089 | 0.13 | 16.81 → 17.02 | 15.67 → 18.96 | 0.05 | 91.85 → 80.27 | 10.68 → 80.44 |
| C mixer | 1 | 2,123 | 0.10 | 8.33 → 8.53 | 6.58 → 9.03 | 0.04 | 49.35 → 56.99 | 3.69 → 54.59 |
| Fibonacci | 1 | 3,500 | 0.08 | 8.56 → 7.24 | 7.86 → 9.86 | 0.04 | 59.07 → 54.86 | 4.83 → 58.39 |
| Kotlin CLI | 58 | 106,115 | 0.20 | 10.52 → 15.25 | 12.79 → 18.53 | 0.19 | 62.47 → 77.16 | 7.53 → 79.87 |
| WAT / UI | 137 | 250,156 | 0.59 | 14.97 → 20.83 | 10.10 → 17.04 | 0.48 | 62.14 → 72.49 | 7.09 → 67.40 |
| Kotlin/WASI | 548 | 1,435,983 | 1.19 | 12.38 → 22.98 | 10.42 → 20.03 | 1.03 | 83.12 → 89.68 | 7.58 → 85.95 |

These are six different modules. They establish the range of costs a host
can encounter. They cannot isolate the cost of each extra byte. For
Kotlin/WASI the paired clean change was +112% [+46, +208] on JVM and +13%
[−39, +111] on Native. The host including the guest grew by 1,927,549
bytes on JVM and 2,960,992 on Native. The latter includes 544,088 bytes
of guest-specific linked text.

On Native the external VM kept its executable up to date after each edit.
AOT relinked even for the empty audio registry because the embedded digest
changed. The Kotlin/WASI edit cost increased by 1,273% [+707, +2,235].
For frequently replaced plugins, scripts and UI, ship the Wasm separately.
Skip Kotlin AOT entirely for a guest with zero emitted bodies. The
Gradle task reports the count. Keep the digest check for installed code.

### Cost of the platform generators

These four-pair [builds](results/builds.csv) contain one guest and one
policy. The two columns per backend give guest-specific code and the
change in **whole package** bytes against the corresponding VM. The
[measurement rules](README.md#interpretation) include registration
helpers in Kotlin class chunks and symbol alignment in linked text.

| JVM input | Kotlin code | Package Δ | Direct class | Package Δ |
|---|---:|---:|---:|---:|
| Scalar | 5,996 | +10,151 | 1,198 | +7,361 |
| Audio | 5,959 | +10,113 | 1,164 | +7,352 |
| State | 5,426 | +9,580 | 849 | +6,944 |
| Suspend | 5,244 | +9,400 | 748 | +6,838 |

The direct generator saved 2,562–2,790 bytes per package. Its four
clean-build and four edited-build [paired intervals](results/relative.csv)
all include zero. Median emission took 58–91 ms for direct classes and
53–103 ms for Kotlin, against total clean builds of 5.73–14.28 s. A
runtime with the hidden-class compiler added 349,911 bytes for each guest.

| macOS ARM64 input | Kotlin text | Package Δ | C text | Package Δ | LLVM text | Package Δ |
|---|---:|---:|---:|---:|---:|---:|
| Scalar | 2,380 | +23,136 | 172 | +24,208 | 172 | +24,256 |
| Suspend | 880 | +23,104 | 160 | +24,176 | 160 | +24,224 |
| Audio | 2,872 | +23,328 | 144 | +24,208 | 144 | +24,256 |

C and LLVM shrank the emitted functions but increased the package by
880–1,120 bytes over Kotlin. All six clean-build intervals include zero.
Of six edits only C on audio showed a reduction, −40.0% [−63.8, −0.4].
C saved 43.3% when built before Kotlin and 36.5% when built after it.
Treating adjacent forward and reverse rounds as one observation leaves
just two [blocks](results/build-order.csv). Their 95% interval runs
from −98% to +1,721%. This result needs replication. The Native JIT
package added 210,096 bytes for either mode. That figure excludes a
system Clang installation. Editing the module without relinking saved
85–93% against Kotlin AOT across the five Native JIT comparisons.
The VM can also keep the guest external. The first call pays any JIT cost.

### Cost of a synchronous JIT request

In [88 independent processes](results/jit-requests.csv) a second store
requested the same sites as the first, sharing only the code cache.
[Eight rounds](results/jit-cost.csv) per policy checked module hash,
guest result, snapshot, fuel, entries, exits, machine code or class
size and zero recompilations. Each cell below is the median of the sum
of requests during one execution. The first request set includes cache
lookup, compilation and loading. The stage columns are separate medians.
The second set includes cache hits and rejections. These diagnostic
timers exclude installation and execution of the guest.

| Host and guest | Generated / requested on first run | Emit (ms) | Load (ms) | First (ms) | Second (µs) |
|---|---:|---:|---:|---:|---:|
| JVM scalar | 1/1 | 36.29 | 0.84 | 39.66 | 16.9 |
| JVM state | 1/2 | 24.99 | 0.37 | 27.19 | 11.9 |
| JVM suspend | 1/2 | 21.64 | 0.61 | 24.31 | 10.4 |
| JVM audio | 1/1 | 22.18 | 0.59 | 24.69 | 11.5 |
| JVM CoreMark | 44/53 | 283.94 | 5.65 | 300.97 | 8,749 |
| JVM CoreMark, closed only | 39/53 | 272.75 | 5.73 | 298.96 | 29,218 |
| macOS ARM64 scalar, patch | 1/1 | 0.087 | 0.010 | 0.102 | 0.46 |
| macOS ARM64 suspend, patch | 1/2 | 0.087 | 0.011 | 0.105 | 0.38 |
| macOS ARM64 scalar, Clang | 1/1 | 0.108 | 225.73 | 225.85 | 0.54 |
| macOS ARM64 suspend, Clang | 1/2 | 0.113 | 230.13 | 230.25 | 0.54 |
| macOS ARM64 audio, Clang | 1/1 | 0.100 | 240.62 | 240.74 | 0.73 |

State and suspension already hit one cached region during the first
run. The Clang loader invokes the external compiler and accounts for
over 99.9% of the first request time. Patching fits a much shorter
lifetime on its supported loops. The JVM spends most of its time
lowering and emitting code before defining the class.

On CoreMark the cache saved 97.2% [96.5, 97.7] of request time.
The 44 hits took 284 µs in total. Eight unsupported bodies and one
unsupported type took another 8.47 ms. Restricting generation to
closed loops added five refusals. The effect on first request time
was uncertain (−3.3% [−21.6, +19.4]). Retrying the 14 rejected sites
cost 28.90 ms on the second store, leaving a smaller saving of
90.5% [89.2, 91.6]. Use full guest timings for the deployment decision.

### Which loops triggered compilation

In the [two-store traces](results/retry-sites.csv), each backend armed
all addressable loops. The 358 first-store requests across the eleven
workload and generator combinations include 87 successful builds, 263
unsupported bodies, three unsupported types and five additional rejections
by the closed-loop rule. The second store reused every successful build.

Matching requests to the [static class layouts](results/jvm-loops.csv)
by module hash, function and body reproduced all six JVM cache sizes.
CoreMark made 54 requests with the Native patcher and 53 with either JVM
compiler. The extra Native request corresponds to an inner loop. Both
JVM policies had already installed its header in a surrounding region
before a separate request became necessary. In the UI guest, a nested
loop and its enclosing loop both triggered compilation and retained
3,121 and 3,434 bytes respectively. Adding the two regions' potential
work would double count their shared portion. Use paid source instructions
for coverage.

### Does remembering refusals pay?

Keep successful artifacts in the shared code cache. Leave the rejection
cache in the [experiment](README.md#fresh-stores-and-rejected-requests).
A FIFO of 256 complete code keys skipped every repeated structural
refusal. It ignored resource limits and loader failures. Checking at
the eighth paid backedge (`bounded`) and before installation (`precheck`)
both failed to establish a [sustained saving](results/retry-jit-stores.csv)
against both the original and the disabled compiler, including the
first store and checking forward/reverse blocks. Only the Native
scalar patcher beat [both VM builds](results/retry-vm-stores.csv) on
that test. Its only request succeeded on the first store.

[Eight rounds](results/retry.csv) used one decode, a shared cache and
one invocation per fresh store. A new process ran each policy in each
round. The two builds included the same study driver, with totals
disabled for timing. The experimental controls and policies increased
the staged JVM classpath from 20,330,535 to 20,340,522 bytes and the
Native executable from 5,987,280 to 5,990,048 bytes.

| Guest and compiler | Stores | Skippable requests per reuse | Precheck vs original, process [95%] | Precheck vs VM in same build, instructions |
|---|---:|---:|---:|---:|
| JVM CoreMark, closed only | 8 | 14 | +0.1% [−2.8, +3.1] | −6.7% |
| JVM Kotlin/WASI | 8 | 33 | −15.5% [−30.4, +2.7] | +3.1% |
| JVM WAT | 16 | 62 | +11.2% [−10.4, +38.1] | +8.8% |
| Native CoreMark | 8 | 54 | −8.2% [−16.8, +1.2] | +128.9% |
| Native Kotlin/WASI | 8 | 33 | −1.4% [−17.1, +17.4] | +11.2% |
| Native WAT | 16 | 62 | −17.3% [−38.7, +11.6] | +12.0% |

On closed JVM CoreMark the seven later stores took 7.6% less time
[−12.1, −2.9] with `bounded` than with the feature disabled. The
whole process interval included zero [−7.7, +2.4]. On Native CoreMark
the apparent process saving of 14.1% against the original fell to
1.0% [−12.4, +11.8] against disabled. The block interval against the
original also crossed zero [−29.1, +4.2]. Even with prechecking,
Native CoreMark took 132.5% longer [97.0, 174.4] than the VM. Of 68
armed sites, 14 had never triggered a request. Unresolved siblings can
keep the function reserved for the dispatcher.

[Six of 616 launches](results/retry-delays.csv) exceeded the
[delay thresholds](README.md#shared-hosts). We repeated the four affected
groups separately and retained the [first series](results/retry-processes.csv).
The one-minute load ceiling was 10 for this series and 14 for the
[224 new processes](results/retry-check-processes.csv), observed ranges
3.66–9.97 and 6.10–13.99. [One new launch](results/retry-check-delays.csv)
was flagged. Both series kept all observations.

In the [confirmation](results/retry-check.csv), prechecking against
the original changed process time by +6.5% [−7.8, +23.0] for unrestricted
JVM CoreMark, +0.3% [−19.1, +24.3] for JVM Kotlin/WASI, −12.1% [−26.3, +4.8]
for JVM scroll and −12.3% [−27.9, +6.8] for Native scroll. Native scroll
still cost 57.9% more [21.3, 105.5] than the VM. On the last 15 stores,
prechecking cut median execution from 27.9 to 7.7 ms. Median link and
installation still took 107 ms against 20.9 ms in the VM. The expensive
part can precede the backedge.

### Which loops to arm

Rejecting code after a hot backedge can cost time even if a compiler
never runs twice. A pending binding reserves the region for dispatch.
It can prevent a register entry before the loop becomes hot. A negative
cache can help only after the first request. Cold siblings never populate
it.

A bounded alternative uses the generator's parameter and local type
requirements before traversing a function. Native stencils also have
fixed local counts. An isolated loop has its own signature, so the
function's result types do not restrict it. This [screen](results/loop-frames.csv)
uses no counters or prior runs. It is an optional argument to
[`visitLoops`](../../wasm-compiler/README.md#platform-code).

| Module | All loops | JVM candidates | Patch candidates |
|---|---:|---:|---:|
| CoreMark | 68 | 58 | 1 |
| Kotlin/WASI | 670 | 1 | 0 |
| WAT and UI | 617 | 3 | 0 |

Across the eleven host, workload and backend combinations, the first
store armed 126 sites instead of 4,014. [Requests](results/admission-sites.csv)
fell from 358 to 108. The screen removed 247 unsupported bodies and all
three unsupported types, leaving 16 unsupported bodies and five closed-loop
refusals. All 87 successful builds, their relative order, cache bytes and
paid compiled work matched the unrestricted policy. Both builds used
eight paid backedges. These totals count the same module again when a
different workload or backend uses it.

On Native CoreMark, register entries rose from 136,473 to 145,843, just
one short of VM execution. The remaining patch candidate never triggered
a request. JVM CoreMark changed from 131,602 to 131,607. The two UI
regions still compiled. Register entry counts alone cannot predict time.

The [first comparison](results/admission.csv) used eight pairs against
each control. Two VMs and two unrestricted JITs separate the effect of the
filter from changing builds. Of 11 groups, none saved whole-process time
against both VMs with a 95% interval below zero. Only Native scalar cleared
both VM controls for [cumulative time from decode](results/admission-vm-stores.csv).
The [440 launches](results/admission-processes.csv) had one-minute load
averages of 6.43–14.00 on JVM and 12.44–19.91 on Native, with respective
ceilings of 14 and 20. Compare policies within a host and workload.

On JVM Kotlin/WASI, filtering reduced the time to link the seven later
stores by 30.6% [13.5, 44.3] against the unrestricted JIT. Over eight stores the whole process changed
by +2.9% [−10.5, +18.3]. Closed-loop JVM CoreMark looked faster against
the same control at −20.3% [−35.7, −1.3]. Grouping adjacent rounds in
opposite order widened that interval to [−41.8, +9.0]. Neither JVM
CoreMark policy nor Kotlin/WASI established a sustained saving against
both VM controls through eight stores.

WAT on JVM made no requests after filtering. Linking the 15 later
stores cost 27.4% less [18.3, 35.5] than unrestricted JIT, yet process
time changed by +10.4% [−9.6, +34.9]. Scrolling used the same module
and triggered two builds. Process time changed by −3.9% [−16.1, +10.1]
against unrestricted JIT and +3.2% [−10.7, +19.3] against the VM in
the same build. Even the JVM scalar fixture took 31.3% longer [18.3,
45.7] than that VM from decode through 32 fresh stores. A fresh instance
per invocation has different costs from a hot instance kept alive for
[hundreds of calls](#how-long-the-host-needs-to-live).

For Native CoreMark, filtering reduced process time across eight stores
by 53.7% [49.2, 57.8] against unrestricted patching. The interval for
opposite-order blocks was [49.1, 57.9] saved. Even then the process
retired 7.1% more instructions than the VM. The time difference against
that VM was +12.9% [+3.0, +23.7], or [−4.0, +32.7] in blocks. No stencil ran to offset the cost of installation.

For Native scrolling, the filter left no sites. Over 16 stores it saved
36.3% [24.7, 46.2] against unrestricted patching, with 40.2% fewer
instructions. Against the VM in the same build the change was +2.8%
[−17.5, +28.1], against the original VM +3.0% [−7.4, +14.5]. WAT on
the same module saved 11.1% of instructions against unrestricted patching,
with process time changing by −5.0% [−15.2, +6.6].

Of the five Native workloads, only the scalar fixture actually patched
code. It had one eligible site before and after the filter. From the
[eighth store](results/admission-vm-stores.csv) onward, cumulative time
including decode beat both VMs, including in opposite-order blocks. Across
32 stores the same-build advantage was 59.4% [31.6, 75.9]. Including
launch and teardown the interval crossed zero at −27.3% [−55.2, +18.0].
There is no reason to filter a single known candidate.

[Six delayed launches](results/admission-delays.csv) selected three
groups for [one independent repeat](results/admission-check.csv).
On JVM WAT, filtering again saved link time on the later stores
(27.7% [4.3, 45.4]). The process difference changed sign to −4.3%
[−15.7, +8.8]. On Native CoreMark, filtering saved 56.2% [51.3, 60.7]
against unrestricted patching. Against the VM it cost +6.1%
[−8.3, +22.8] and again retired 7.1% more instructions.

Native Kotlin/WASI showed a −9.7% [−19.6, +1.3] process change against
unrestricted patching in the first run and −12.7% [−20.3, −4.4] in the
repeat. Neither run beat both VMs. The ceiling of 20 for the [120 new
processes](results/admission-check-processes.csv) admitted loads of
11.00–19.99 on JVM and 15.52–19.98 on Native. Keep all [17 delayed
observations](results/admission-check-delays.csv) in this repeat.
The wider intervals limit conclusions about small differences.

Use the generator filter when a host explicitly requests discovery of
JIT sites across an unknown module. It avoids reserving unsupported loops
without retaining negative cache entries. Keep automatic JIT off. A host
with a known, profitable candidate can request that region directly.

## Deployment by target

Keep the register VM as the automatic choice. Select a compiler for a
specific workload only after measuring the full call sequence in the
intended host. For a known guest, include static code in the comparison.
Restore portable state first. Missing code, profiles, executable memory
or a compiler on the receiver must leave the VM usable.

| Host | Explicit choices and limits |
|---|---|
| JDK 17 on macOS ARM64 | Choose Kotlin AOT for a stable, closed region with measured reuse. Consider a class file for package size. A scalar hidden class cost 118 ms through the first call and crossed the VM from 512 calls in one package, 1,024 in the other. On CoreMark the two JIT policies took 1.13 s and 1.08 s through one call vs 0.95 s in the VM. The larger package gave no sustained crossing through 64 calls. |
| macOS ARM64 Native | Choose static C for a known counted loop. The scalar and suspension fixtures first took 0.233 and 0.384 ms in C, 0.325 and 0.576 ms with dynamic patching. The patcher's VM crossings moved from 2 and 4 calls to 32 and 4,096 in another package. Clang took over 200 ms at first use and required thousands of calls. Exclude both loaders from the default CLI. |
| Linux ARM64 Native | The two-vCPU VM favored static C for short runs. Patching the scalar loop started at 304 µs vs 217 µs in C. It took 256 calls to establish a sustained advantage against C. Patching the suspendable loop still lost to C at 16,384 calls. |
| Linux x64 Native | Use the VM, or a separately tested static artifact. Emulation checked the dynamic adapters, fallbacks and recovery. No physical x64 crossover has been measured. |
| iOS ARM64 | Offer VM and static code only. Simulator execution and device linking establish compatibility. Device build and latency budgets require a measurement on the target device. |
| Android | Ship the Core VM. The Android target has [JDK host tests](../../README.md#supported-targets). The optional compiler has no Android target. HotSpot hidden-class timings cannot predict ART costs. |

The [two packages](#how-long-the-host-needs-to-live), [Linux runs](#linux-generator-comparison)
and [delivery tables](results/DELIVERY.md) give the full range of
measured thresholds and setup costs. These experiments include decode,
link and on-demand work. A separately built host must also clear the
[build cost](#paying-for-a-build). Use the [region study](../optimizing/REGIONS.md)
for later compiler, host import and live-reference experiments.

## Recovery with and without a prepared host

[Entry recovery](results/entry.csv) measures restore and continuation on
a linked receiver. The [312 entry processes](results/entry-processes.csv)
restored one image per export across all policies and both hosts.
The server cases use a mid-loop image. Each of their totals also includes
the timed preparation of the receiving store and, for the first restore,
decoding the module. Neither series charges file I/O to the guest. The
paired calculation sums phases within a process before taking ratios.

In the four-pair JVM generator comparison, the second store recovered
`suspend` in 4.79 ms with the VM, 1.18 ms with Kotlin and 1.42 ms with a
direct class. The paired changes were −76% [−88, −54] and −74% [−82, −62].
The corresponding cold changes were −16% [−72, +151] and −18% [−53, +45].
A warm process can benefit from compiled continuation without a clear
advantage for the first request. The Native Clang cold median for the same
case was 267 ms against 0.80 ms in VM mode. A receiving process should
be able to resume immediately using the VM.

## Portability checks

* The [multi-loop fixture](src/commonTest/relocated.wat) exposed a
  limitation in the Native benchmark adapter. C and LLVM IR used the
  first site and the dynamic adapter only armed three named fixtures.
  With [module-wide enumeration](README.md#correctness), the four
  desktop Native backends skipped the unsupported i64 site and executed
  both i32 loops with the correct multiplier, result and fuel on macOS
  ARM64, Linux ARM64 and Linux x64 under QEMU. The JVM backends and
  Kotlin AOT compiled all three. Both iOS archives linked ten C and
  LLVM entry points without a dynamic loader. The simulator executed
  the two nested loops. Setting the module budget to zero suppressed
  both static kernels. The original three single-loop inputs still
  produced byte-identical static kernels and a matching registry.
* [The scalar IR check](../tools/ir-check/Check.kt) matched JVM and Native
  reports for 2,217 Core operands and 18 benchmark binaries, including
  603,039 stack maps, 15,578 basic blocks, 8,418 edges and 243 natural
  loops. The same source loop can occur in a containing plan and an
  isolated plan.
* [The pinned corpus](../../wasm-tck/README.md#pinned-scheduled-conformance-gate)
  passed all 65,199 commands in 258 manifests with no exclusions.
  Generated Kotlin installed 3,998 functions and recorded 177,579 entries
  on each of JVM, macOS ARM64, the iOS ARM64 simulator, Linux ARM64 and
  Linux x64. The JVM bytecode run used hidden classes and installed 3,998
  functions with 177,742 entries. Counts include repeated instantiations
  and start functions. All eight [transfer fixtures](../../scripts/verify-snapshot-transfer.py)
  matched across JVM, macOS and the iOS simulator. Linux ARM64 and x64
  each restored those bytes, then exchanged fresh images in both directions.
* Under x64 emulation, two debug WASI Preview 3 runs timed out on
  `http-fields.wasm` and `http-request.wasm`. The optimized test binary
  passed 48/48 with the same 60-second timeout, fixtures and validated
  stack checks. For a [release test](../../wasm-tck/README.md#reproduce-the-pinned-run)
  use `-Pkwasm.tck.hostRelease=true :tck:linkReleaseTestLinuxX64`.
* [HotSpot inspection](inspect_jvm.py) found C2-compiled machine code
  for both the direct and hidden scalar and suspendable classes. Each
  had a backward branch around the guest XOR. This checks code generation
  independently of the timing results.
* The state and suspendable guests produced identical 372- and 364-byte
  fuel images across ARM64 and x64. Explicit pauses after label transfer
  833 gave 363 and 354 bytes. The [transfer probe](transfer.py) resumes
  in fresh processes and checks the result and code entries. The receiver
  needs the original Wasm and compatible host bindings. Compiled code is
  optional. For the other 13 cases the [export-entry probe](recovery.py)
  compared identical images from the VM, platform kernels and deterministic
  Kotlin AOT on JVM and macOS. Two fresh stores in each receiving process
  resumed the same image, including reattached WASI streams.
* The [standalone static fixture](../../wasm-compiler/src/commonTest/kotlin/io/heapy/kwasm/compiler/StaticCompilerTest.kt)
  ran with only the generated source and a small caller. A 5,221-byte JVM
  jar (Kotlin runtime separate) and release executables on macOS ARM64
  (600,352 bytes), Linux ARM64 (621,592) and Linux x64 (589,400) produced
  the same 65,826-byte idle image after updating an i64 global and an
  unaligned memory location. A regular JVM restored each image and
  continued. These builds contained no guest binary, VM or compiler.
  [Strict mode](../../wasm-compiler/README.md#static-host) supports bounded
  integer leaves with proven memory accesses. It rejects imports, starts
  and suspension.
* Static C and LLVM IR passed the iOS simulator checks. The device test
  linked for arm64. Both archives contained all six kernels and no JIT
  loader. The [desktop ABI test](abi.c) ran on macOS ARM64 and both
  Linux targets. It checked the full 128-bit spill across scalar FP
  register reuse, including a NaN payload and negative zero, and inspected
  page permissions after code publication.
* The [stripped iOS arm64 probe](../../scripts/verify-ios-core-footprint.sh)
  measured 876,744 bytes for Kotlin and coroutines and 1,911,808 bytes
  with the default runtime. The 1,035,064-byte increment grew by 32 bytes
  over the checkout with fixed kernels and profiling. This probe decodes,
  validates, instantiates and runs a constant export. Generated guests
  and `:compiler` are separate costs.

## Default VM regression check

The [before/after runs](results/regression.csv) compare the earlier
runtime and the AOT/JIT build with every optional backend disabled.
[All process pairs](results/regression-pairs.csv) retain launch order
and the arithmetic mean of the five samples in each process.
Each of 15 workloads used eight pairs of processes on each physical host.
Native estimates ranged from −3.69% to +1.93%. JVM estimates ranged
from −6.79% to +9.40%. These are paired log ratios. Separate medians
need not move by the same amount.

Two JVM estimates above +8% had wide intervals. A second series of 16
fresh pairs per workload changed JSON parse from +9.40% [−10.85, +34.24]
to −2.34% [−11.81, +8.14] and local transfer from +8.19% [−3.89, +21.79]
to −4.71% [−16.59, +8.85]. Keep both series. The suspected slowdowns
did not reproduce. These intervals cannot exclude smaller regressions.
The compiled-out Native controls shifted by +1.82% [0.76, 2.89] for
Fibonacci and +1.22% [0.46, 1.99] for JSON. They disable cooperative
execution and are only diagnostic.

## Measurement environment

Apple M4 Max, 36 GiB, macOS 27.3.1 arm64, Kotlin 2.5.0, OpenJDK
17.0.21.1+5 with `-Xms64m -Xmx512m -Xbatch`, Apple Clang 21.0.0.
Release builds used register variant C. Additional stack checks were on
for correctness tests and off for timing. [The protocol](README.md#interpretation)
defines the fixed work, phases and counters.

Linux ran inside a two-vCPU ARM64 Docker VM with kernel 6.8.0-117.
The x64 study used QEMU 10.0.13 for the benchmark binary.
Kotlin/Native Clang 21.1.6 cross-compiled
the C and LLVM IR archives. Runtime C used Clang 14.0.6 on ARM64 and
14.0.0 on x64. Compare policies within a target. These results cannot
predict physical x64 or iOS device performance.

Three x64 comparisons stopped under the system QEMU 7.0.0. A Clang
frontend failed once. The guest returned the expected scalar result
through VM fallback and the harness rejected the missing code entry.
Two other attempts produced ARM64 emulator core dumps while running
the Clang and static LLVM policies. The replacement emulator ran fresh
comparisons on the same binaries. Failed runs contribute no timing samples.

A HotSpot pilot found additional compilation at about 2,600 and 5,300
invocations of small guests. Three 512-call warmups still charged both
events to throughput. The reported JVM windows follow the longer fixed
schedule. First-call and cumulative measurements have no warmup.

[Individual batches](results/warmup.csv) explain why first-call and hot
costs alone cannot predict a break-even point. In the four-pair JVM
matrix the direct scalar class saved 67.5% [39.7, 82.5] on the second
call. Calls 9–16 took 158% longer [51, 342] than in the VM. By calls
513–1,024 the class saved 84.3% [79.1, 88.3]. The cumulative time
including setup stayed ahead from the 512-call observation under the
ordinary paired interval. Requiring an advantage in the
[forward/reverse blocks](results/crossover.csv) as well leaves just the
last point at 32,768 calls. On macOS ARM64 the on-demand Clang backend saved 27.4% [9.5, 41.8] in the warmed
suspendable workload. Its first call took 277 ms against 4.29 ms in the VM.
Even at 16,384 calls the cumulative change was inconclusive at −9.5%
[−48.7, +59.8]. These are pointwise intervals on separate process series.

The archived [initial comparison](results/initial.csv) and
[pass experiment](results/ablation.csv) used an earlier build, eight pairs
and three warmup batches followed by five samples for repeated calls.
All 108 rows match the corresponding four-pair groups in
[calls.csv](results/calls.csv) on input hash, batch size, source work,
compiled work, kernels, entries and exits. Keep the timing series separate.
The earlier JVM window includes late compilation. The cost of losing the
range proof on Native arithmetic was +19.2% [19.2, 19.3] in instructions
and +8.3% [7.0, 9.7] in elapsed time. Only the instruction effect is clear
in both series.

### Process order

In the four-round macOS matrix, 23 of 103 JVM and 22 of 91 Native
comparisons with the VM had a primary time interval below zero. This
uses whole-process time for CLI and warm invocation time elsewhere.
In all 45 comparisons the estimated change was still negative when
the candidate ran first and when it ran second relative to the VM.
Counting each complete forward/reverse block as one observation left
9 JVM and 12 Native intervals below zero. This gives just two independent
blocks and one degree of freedom. On the JVM, for instance, Kotlin AOT
on audio saved 95.4% when run earlier and 90.3% when run later, but the
block interval spans zero. [The order check](README.md#combined-reports)
keeps the original timings. Use the independent single-guest builds to
check repeatability before recommending a mode.

For each host the [repeatability table](results/repeatability.csv) covers
39 distinct export and policy pairs for that primary metric. Count a pair
once if at least one matrix group matches its work and **both** packages
beat their own VM with upper bounds below zero. Thirteen pairs met this
test on each host. Requiring [forward/reverse block intervals](results/order.csv)
below zero in both packages left seven on JVM and eleven on Native. None
of the eleven or seven ran the linked Kotlin suite, CLI or a UI/WAT export.
All thresholds here describe these inputs on the measured host. They
are unsuitable as unconditional thresholds for a runtime tier change.
