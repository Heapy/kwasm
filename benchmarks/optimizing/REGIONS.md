# Which Kotlin/Wasm calls to optimize

See also the [IR analysis plugin](../compiler-plugin/README.md), running
inside the Kotlin/Native compiler and separately on both hosts.

Apple M4 Max, macOS 27.3.1, Liberica 17.0.21+5 with `-Xbatch`, Kotlin
2.5.0 release Native. The same [module inputs](../module-study/README.md)
and one warmup preceded each [independent run](README.md#counting-rules).
[Stepped traces](results/work.csv) matched across hosts, including call
targets, work, exits and the first compiler refusal for each visited region.
All five inputs balanced, without missing fuel or overflow.

## Where the time goes

[Guest samples](results/profiles.csv) are percentages of all stack requests
served by the execution owner in eight seconds. They include callees.
Rows overlap. The two barriers in each row are the first actual lowering
refusal and the next dependency on that path in the decoded guest.

| Input and region | JVM | Native | First barrier | Next dependency |
|---|---:|---:|---|---|
| WASI suite, `nativeIndexOf` loop | 50.96 | 51.67 | ref local | length and nested comparison |
| WASI suite, `regionMatchesImpl` | 42.45 | 41.70 | ref local | vtable and typed length call |
| WASI suite, its loop alone with callees | 25.75 | 26.11 | ref local at PC 6 | vtable, checked cast and two typed reads |
| WASI suite, `String.get` | 20.40 | 20.55 | ref parameter | cast, range check and conditional materialization |
| Echo, `regionMatchesImpl` | 0 | 0 | no execution | — |
| Echo, `ByteArray.get` | 7.80 | 7.53 | ref parameter | field, length, range check and signed byte |
| Echo, `ByteArray.set` | 7.41 | 7.28 | ref parameter | same checks followed by a write |
| WAT compiler, `String.get` | 5.14 | 5.87 | ref parameter | same reads in a different module |

Of 5,141,680 paid operations in the suite, register programs handled 627,512
and inline shortcuts 1,238,172. The 15,411 comparisons entered the inner
loop 15,450 times and left early 15,406 times. Optimizing only the
backedge would miss almost all the work. [Both getter sites](results/targets.csv)
observed exactly one target in the same instance, 15,450 calls each.
Across the suite 66,124 of 67,177 typed calls had one observed target.
The second export of the same bytes uses only 493 typed calls, 432 at
single-target sites. That is a reason for a guard and an unseen input.

[Main thread profiles](results/host.csv) cross-check the mechanism with
guest observers disabled. JFR reported 205, 161 and 201 execution samples
in the suite, echo and CoreMark. macOS `sample` reported 4,210, 4,304 and
3,908 main thread stacks. Ignore the first JFR trial, whose fixed delay
included startup. The script now selects an eight-second window ending a
second before teardown. For Native it waits for the first successful result.

| Input | JVM top self frame | Native top self frame | JVM / Native self in `pushGuestCall` |
|---|---|---|---|
| WASI suite | checked dispatch 36.6% | interpreter 16.0% | 6.8% / 5.3% |
| Echo | checked dispatch 37.9% | interpreter 15.7% | 9.3% / 9.2% |
| CoreMark | register leaf 47.3% | register leaf 16.1% | 1.5% / 2.1% |

Inlining and sampling granularity differ between hosts. On Native 4.35%
of suite samples ended in plan lookup. On the JVM `pushGuestCall` including
children appeared in 28.8% of suite samples. CoreMark already pays
73,993,679 of 79,965,131 operations in register programs. It needs a
separate test of dispatch, memory access and call boundaries.

## First decision

Start with the typed reads in the inner comparison. Check a cheaper VM
alternative on the full programs first. A bounded symbolic walk can
recognize a read through local helpers, including the slow arm which
materializes a string. Only the read-only path is eligible. A failed
predicate, cast, capacity check or out-of-range index replays the body with
its operands intact. Never infer that a field stays unchanged across calls.
The first comparison left writes in the interpreter. The [compiler
plugin](../compiler-plugin/README.md#array-operations) tests terminal
writes separately. Both use a frozen VM and a same-build control.

[Separate release checks](results/indexed-sites.csv) observed 42,426,
2,426 and 2,899 completed reads for suite, echo and WAT respectively.
The suite skipped dispatch for 35,571 of 35,617 `String.get` calls.
46 went through the normal dispatcher. Total paid work on the shortcut
was 1,518,378, 64,805 and 70,087 operations. Both hosts matched the
stepped result and fuel. These counts establish execution only.

## VM read prototype

[Four fresh, interleaved process pairs](results/indexed.csv) per host and
input. Original uses the frozen AOT/JIT runtime, rebuilt with the same
driver. Off and on use one binary. The first call includes decoding and
linking. Warm is a mean per invocation within each process, then a paired
log ratio with a 95% Student interval. Instruction counts cover the entire
process. Values are percentages.

| Guest | Host | Off vs original, warm | On vs off, warm [95%] | On vs off, first | On vs off, CPU instructions [95%] |
|---|---|---:|---:|---:|---:|
| WASI suite | JVM | −8.2 | −12.7 [−34.9, +16.9] | −6.7 | −10.0 [−10.7, −9.3] |
| WASI suite | Native | +7.1 | −21.5 [−37.7, −1.0] | −0.5 | −18.0 [−18.5, −17.5] |
| Echo | JVM | −10.4 | −15.8 [−31.1, +3.0] | −8.6 | −5.0 [−5.3, −4.8] |
| Echo | Native | −5.8 | −11.0 [−26.1, +7.2] | −2.4 | −9.6 [−9.9, −9.4] |
| WAT | JVM | −15.7 | −0.9 [−35.0, +50.9] | −7.2 | −3.0 [−3.4, −2.6] |
| WAT | Native | +0.2 | +1.2 [−26.9, +40.1] | −13.1 | −6.4 [−7.2, −5.6] |

Host contention makes the off-versus-original wall-time estimates particularly
noisy. Native off retired 1.2% [0.9, 1.6] more instructions on the suite and
1.3% [1.0, 1.5] more on echo. JVM suite RSS grew by 4.3% [0.4, 8.4]
when enabled. No first-call interval excludes zero. The only warm interval
below zero is the Native suite versus off. Against the original it is
−15.9% [−42.4, +22.8]. Keep the shortcut opt-in and use it as the VM
control in the independent comparison with the typed loop.

## References and guarded calls

The input, controls and protocol are those above. A single loop was selected
from the stepped suite by local typed-call count after eligibility on both
backends. No profile or guest-specific identifier is consulted by the runtime.
The managed register backend and Kotlin AOT take the same SSA and exit maps.
Dispatch executes the reads in the loop and publishes before each call.
Guard additionally checks the actual owner, compatible type and predicted
function. Inline can complete the guarded leaf through its last call checkpoint.

[24 release runs](results/managed.csv) cover three modes, two generators,
two inputs and two hosts. Each suite call charged 5,141,680 source operations.
Dispatch and guard each entered 61,761 times, completed five regions, charged
494,532 operations and exited 61,756 times. Inline completed 30,896 of 30,900
typed reads and charged 1,761,268 operations including callees (34.25%).
It still exited 30,860 times, including 15,450 ordinary calls, 15,406
returns and four typed calls. There were no target mismatches. Of 30,865
entries, 15,410 performed at most three operations. No policy entered the
selected loop on the held-out echo requests. There is still a binding cost.

[Four independent pairs](results/managed4.csv) per host compared all modes
on the full suite. Values are changes in percent relative to the same build
with optimization off. Intervals are paired 95% intervals for warm time.
Instructions cover the whole process. Each timed arm had a separate
diagnostic run.

| Mode | JVM warm | JVM instructions | Native warm | Native instructions |
|---|---:|---:|---:|---:|
| Indexed VM | +2.7 [−18.8, +29.9] | −9.7 | −6.3 [−9.8, −2.8] | −17.7 |
| Register dispatch | +20.0 [−18.5, +76.5] | +13.6 | +38.3 [+18.5, +61.3] | +24.0 |
| Register guard | +30.5 [−1.8, +73.5] | +13.8 | +29.7 [+14.5, +46.9] | +24.1 |
| Register inline | +11.3 [−22.6, +60.2] | +0.6 | +1.3 [−18.5, +25.8] | −1.5 |
| Kotlin dispatch | +29.5 [−4.6, +75.9] | +12.1 | +27.1 [+2.0, +58.4] | +22.6 |
| Kotlin guard | +26.7 [−6.7, +71.9] | +12.2 | +14.8 [−9.6, +45.8] | +22.3 |
| Kotlin inline | −3.5 [−30.7, +34.5] | −1.9 | −13.1 [−49.6, +49.6] | −3.2 |

The original control was rebuilt with the same driver. Against it the Native
indexed change was −11.3% [−22.8, +1.9], Kotlin inline −17.7% [−47.8, +29.8].
JVM Kotlin inline was −12.2% [−37.4, +23.0]. There is no confirmed reduction
in time to the first result for any mode. The Native register dispatch and
guard modes had first-result penalties of +11.7% and +19.1% respectively.
Use those modes for ablation tests only. The [direct edge](#linking-one-string-comparison)
and [early returns](#when-a-larger-region-saves-time) have separate controls.

The register program reported 800 payload bytes. The three Kotlin registries
used 13,596 / 14,175 / 14,181 bytes of source and 13,632 / 13,671 / 13,690
bytes of JVM class files including callable references. The Native text
symbols of the generated loop and its callables span 25,512 bytes together
(`nm -n`, including alignment). The multi-policy harness was 20,158,992
bytes on JVM and 12,957,544 on Native including the compiler and comparators.
For single-policy distribution costs use the [module study](../module-study/MODULES.md).

### Correctness and allocation control

The checked JVM and macOS ARM64 runs matched 65,199 pinned Core commands.
Each managed backend recorded 113 entries in the conformance run. The
[IR scan](results/ir.csv) included 2,497 modules and 603,397 stack maps.
[Snapshots](results/transfer.json) from a call and a backedge were byte-identical
across both backends and JVM, macOS ARM64, Linux ARM64 and emulated Linux x64.
A cold VM on each host recovered the result and 9,790 units of remaining
fuel. The first 14 reference tests per Linux host expanded to 32 tests
covering linked procedures, region selection and profiles. Emulated times
are excluded.

[Allocation probes](results/allocations-before.csv) compare short and long
loops in two fresh processes per host. The numeric control stayed within
three bytes on JVM and one object on Native across 1 to 8,192 iterations.
The live guest heap returned to zero after each micro workload. After the
full suite, both hosts reported 386,846 live guest bytes in all four modes.
Managed scratch retained zero references after publication. Native showed
one additional allocation per array read in every mode, even in the VM.
That cost warranted a separate bounds-check experiment.

### Array bounds

The isolated change replaces membership in the guest array's `indices`
property with one unsigned comparison against its size. This rejects negative
indices and avoids constructing an `IntRange` on Native. The VM, speculative
indexed read and both generated backends use the same test. The trapping
path still reports the original Wasm instruction. The input, driver, AOT
source and allocation probes were unchanged.

[Before](results/allocations-before.csv) and [after](results/allocations-bounds.csv),
Native objects per warmed call. Medians use two fresh processes of five probes
each. All epochs were adjacent. No guest live-byte count changed.

| Workload | VM before → after | Indexed before → after | Managed register and AOT before → after |
|---|---:|---:|---:|
| 8,192 reads | 8,221 → 29 | 8,221 → 29 | 8,221 → 29 |
| Kotlin/WASI suite | 153,499 → 100,696 | 117,974 → 65,125 | 184,337 → 131,530 |
| Kotlin/WASI echo | 13,566 → 8,291 | 13,289 → 8,014 | — |
| WAT compilation | 79,037 → 73,894 | 77,452 → 72,308 | — |

The JVM already eliminated almost all transient range objects. The suite
VM used 3,947,352 → 3,946,536 bytes, with no change in the other three modes.
The surviving excess of 30,834 Native objects for the two managed backends
over VM warrants an independent check of type comparisons and exits.

## Calls, exits and reentry

[Totals](results/edges-calls.csv) and [per-site traces](results/edges-sites.csv)
matched on JVM and macOS ARM64. The traces were collected separately from
timings. Setup and bind columns in this diagnostic capture a single process.
All rows below use the same bytes and charge as the stepped execution.
Nested work is already counted in the parent.

The terminal projection first computes which blocks can reach the header
in the original graph, including successors of calls and every table edge.
Two extra CoreMark loops actually ran. `2/5.49.3.8.17` paid 1,761,298 units
in 6,000 entries and `3/42.3.8.17` paid 8,878 in 30. Both always exited.
Register work rose from 73,993,679 to 75,763,855 of 79,965,131 units.
The same selector made no difference to Fibonacci or the WAT compile.
The [full IR check](results/ir.csv) found 36 extra register plans and 54
extra flow graphs. An unconditional exit can leave a declared result tuple
unreachable, as in the pinned `loop.0.wasm`. The synthetic end still needs
slots for it. [Regression](../../wasm-core/test/wasm/core/TerminalProjectionTest.kt).

| Input and policy | Compiled entries | Unpaid exits | Linked calls | Child exits | Child units |
|---|---:|---:|---:|---:|---:|
| CoreMark, first edge via dispatcher | 205,600 | 102,400 | 0 | 0 | 0 |
| First edge inline or shared | 800 | 0 | 102,400 | 0 | 25,537,600 |
| Both edges and terminal projection | 10,600 | 7,000 | 124,622 | 2,800 | 25,823,020 |
| Same, retry at paid backedge | 8,300 | 6,200 | 123,122 | 1,500 | 25,778,320 |
| Same, retry on new invocation | 6,800 | 4,700 | 123,122 | 1,500 | 25,778,320 |
| Kotlin/WASI, typed reads only | 30,865 | 30,860 | 0 | 0 | 0 |
| Add one direct edge | 15,415 | 15,410 | 15,450 | 0 | 138,918 |
| Scroll, dispatcher | 1,088 | 595 | 0 | 0 | 0 |
| Scroll, linked | 136 | 119 | 476 | 0 | 13,804 |
| Scroll, retry at paid backedge | 119 | 119 | 476 | 0 | 13,804 |
| Scroll, retry on new invocation | 425 | 17 | 68 | 0 | 1,972 |

The small inline budget rejected both CoreMark children. Dispatch and
shared fallback recovered the corresponding full-budget traces. The
layout child fit both budgets. The enclosing `try_table` stays in the VM.
All variants reproduced all five arguments of each of the 119 placement
calls in order, and spent 24,024 units. Waiting for the next invocation
skips useful work after the first placement. Each of the remaining direct
calls reenters the standalone optimized function. Counting exits alone
would favor this choice.

The suite still has 15,406 returns and four unpaid typed calls after linking
the comparison. All four misses failed the read guard on the second indexed
access. The receiver resolved to the same local target on all 30,900 checks.
The probe includes the original call operands in every recovery map.
The [two-frame test](../../wasm-compiler/src/commonTest/kotlin/io/heapy/kwasm/compiler/LinkedProceduresTest.kt)
exercises an exit in the child after changing state, including a resumed
throw caught by the VM. With two frames, two locals and a live caller
operand, the child fits in four operand slots. Reducing the frame or local
limit by one traps before either write. Reducing only operand capacity
by one preserves both writes and traps before the import. For both forms
of linkage, guest frames and fuel matched stepping on JVM and macOS ARM64.

[Inline and shared code](results/transfer.json) on
all four hosts produced the same 417-byte mid-call image. Each fresh VM
recovered the caller and child, returned the three values and retained
9,941 units of fuel with no executable or profile installed.

Retrying a failed plan inside a branch could reuse
a recycled control with stale code. The dispatcher now reloads the body at
a retry, and executes the unpaid instruction once before another attempt.

### Linking one string comparison

The [four-pair diagnostic](results/edge-strings.csv) added the direct
comparison to a loop that already inlined guarded reads (`aot-inline`).
Inlining the direct edge retired 3.4% fewer process instructions on JVM
and 5.1% fewer on Native. Sharing it saved 3.4% and 5.0%. Against the VM
these linked forms saved about 5% and 8%. The indexed read path on its
own saved 9.7% and 18.0%, respectively.

[69 of 72 suite processes](results/edge-strings-processes.csv) exceeded
both [delay thresholds](../module-study/README.md#shared-hosts). All
observations are included. Neither link strategy established a warm-time
advantage over guarded reads. Use this build to check which transfers
were removed. Use the [separate comparison](#compiling-the-caller-of-a-hot-loop)
with counters disabled to decide whether to compile a larger region.

In the same four rounds on Echo, neither generated arm entered compiled
code. The shared arm retired 2.0% [+1.5, +2.4] more instructions on JVM
and 10.1% [+9.5, +10.6] more on Native than the VM. Indexed reads,
which can also select byte-array accesses, retired 5.1% and 9.6% fewer.
The Native warm-time change for indexed reads was −11.2% [−21.9, +0.9].
The [same bytes](results/edge-strings-processes.csv) support two exports
with very different call paths. Training on one gives no evidence that
code should be installed for the other.

### Placement calls during scrolling

[Four diagnostic pairs](results/edge-scroll.csv) executed the same layout
export on every frame. The only change between the three generated rows
below is how the caller reaches its leaf function. Times compare the
complete warm frame to the same-build VM. Separate traces checked the
order and arguments of all 119 placements.

| Link policy | JVM time [95%] | Native time [95%] | Process instructions, JVM / Native |
|---|---:|---:|---:|
| Dispatch | +27.2% [+9.5, +47.8] | +80.2% [+24.7, +160.4] | +21.2% / +72.3% |
| Inline | −63.3% [−73.7, −48.8] | −46.6% [−65.9, −16.5] | −33.9% / −46.2% |
| Shared | −62.8% [−73.2, −48.5] | −49.2% [−72.5, −6.4] | −34.2% / −46.4% |

Both linked forms saved warm time in both launch orders. With just two
opposite-order blocks, both JVM intervals include a slowdown. On Native
the block intervals remain below zero against the same-build VM only.
[34 of 64 launches](results/edge-scroll-processes.csv) exceeded the delay
thresholds. Deferring reentry until a new invocation made the shared path
64.3% slower [+18.2, +128.5] than the VM on Native. A placement must
leave compiled code, but the caller has already made progress when it
resumes. Keep reentry after that progress.

A [separate phase run](results/edge-imports.csv) started the clock just
before the layout invocation and stopped it at the first placement. Sharing
the child changed that latency by −53.3% [−72.3, −21.1] on JVM and +14.4%
[−14.0, +52.0] on Native. Opposite-order intervals include a slowdown on
both. [27 of the 64 processes](results/edge-imports-processes.csv) exceeded
the delay thresholds. The improvement in time for a complete warm frame
does not establish an earlier first callback.

### How many layout calls amortize setup?

Each [fresh process](results/link-frames-processes.csv) decoded and
bound the original UI module once. The same layout export ran up to
16,384 times with 119 host placements per frame. Eight pairs per host,
no diagnostic counters during timing, zero launches above both delay
thresholds. [Separate traces](results/link-frames-coverage.csv) confirmed
24,024 units of fuel per frame, 136 compiled entries and 119 exits with
either link strategy. With dispatch the same call needed 1,088 compiled
entries and 595 exits.

| Host and policy | [First sustained win](results/link-frames-crossover.csv), frames | [Time through 16,384 frames](results/link-frames.csv) [95%] | [Frames 8,193–16,384](results/link-frames-warmup.csv) [95%] |
|---|---:|---:|---:|
| JVM dispatch | — | +11.6% [+6.2, +17.3] | +24.5% [+14.2, +35.7] |
| JVM inline | 8,192 | −27.9% [−33.3, −22.0] | −65.7% [−72.0, −58.1] |
| JVM shared | 8,192 | −28.4% [−33.8, −22.6] | −66.7% [−71.9, −60.5] |
| Native dispatch | — | +89.6% [+79.7, +100.2] | +94.5% [+80.6, +109.5] |
| Native inline | 4,096 | −39.2% [−46.7, −30.5] | −40.4% [−46.9, −33.0] |
| Native shared | 2,048 | −39.5% [−45.5, −32.7] | −39.5% [−45.8, −32.5] |

Percentages compare with the same-build VM. The [threshold](#paying-for-setup-over-successive-calls)
also checks the original VM and adjacent pairs in opposite order. On
Native the shared strategy initially cost 70 ms more on average, a
paired change of +49.4% [+8.0, +106.8]. Relative to the original the
first-frame interval includes zero. On JVM sharing changed the first
frame by −0.03% [−5.6, +5.8]. Per process, sharing saved 27.2% on JVM
and 39.4% on Native versus off, 23.0% and 39.6% versus the original.
The shared and inline cumulative intervals against one another include
zero. Peak RSS changes versus off are unresolved on both hosts.

Keep the VM for short sessions and unknown modules. For repeated layout
in a prebuilt host prefer a shared child and return to it after the host
call. The guest exercises the binding and computes placement geometry.
These counts give no estimate of UI rendering time or event latency.

### Recursion and stack limits

On the original 63-byte Fibonacci module, the [stepped and compiled runs](results/recursive-stack.csv)
agreed on all 29 guest frames, PCs and 261 units of fuel when either the
frame or local slot limit was 29. With four operand slots they trapped at
the same seven frames and 280 units. At the exact limit of 30 frames and
30 locals all six policies returned 832,040 at a cost of 28,271,634.
The checked JVM and release JVM and Native traces matched byte for byte.

[One register entry](results/recursive-sites.csv) already handled all
2,692,537 calls in the VM. [Kotlin AOT](results/recursive-calls.csv) left
the recursive edge to the dispatcher. Retrying at every eligible PC made
5,385,073 entries and 2,692,536 exits. Waiting for a paid backedge or
the next invocation gave the same counts as each other on this loop-free
guest, with 2,692,537 entries and 1,346,268 exits.

The [diagnostic control](results/edge-fib.csv) illustrates why the plan
must actually change. Enabling terminal projection on Native appeared
to save 23.0% [15.3, 30.0] on warm calls. Both modes used exactly one
register entry and no compiled entries. Process instructions changed by
−0.1% [−0.3, +0.1]. The time interval includes zero when [adjacent rounds](results/edge-fib-processes.csv)
are grouped [−44.6, +7.0], and against the original VM the estimate is
−2.0% [−35.1, +47.9]. Credit no improvement to projection here.

[Four counter-disabled pairs](results/recursive.csv) confirmed that
compiling the caller at every recursive level cost 25.8× the VM's
warm time on JVM and 39.1× on Native. Even the best deferred alternative
cost over 25× and 34× respectively. Waiting for the next paid backedge
reduced process instructions relative to eager retry by 16.9% on JVM and
11.6% on Native. Its warm-time intervals still span −30.8% to +37.6%
and −34.7% to +25.1%. [All 48 launches](results/recursive-processes.csv)
are included. The VM also beat Chasm on warm time by 65.2% [44.4, 78.2]
and 66.1% [48.3, 77.8].

[Separate checks](results/recursive-coverage.csv) found the same 28,271,634
units of work throughout. [Trying again less often](results/recursive-impact.csv)
cannot recover the register VM's ability to execute the recursive tree
in a single entry. Leave such calls in the VM. We removed both delayed
policies and their per-control state from the runtime. They gave no
confirmed speedup on this example and lost work after placement imports.
The [study patch](reentry.patch) preserves both for reproduction.

### Compiling the caller of a hot loop

A region ending at the loop boundary lost 15,406 early returns from
`regionMatchesImpl` to the VM. Each of the 15,411 invocations also
loads two lengths before the loop. The short field reader includes a
cast and a local tee, so its body has five operations. The old size
filter rejected it before checking its effects. A [typed-call fixture](../../wasm-compiler/src/jvmFixtureGenerator/string-views.wat)
entered twice with the old filter. Allowing five operations lets the
existing structural check recognize the getter. The fixture now executes
one entry, three guarded reads and no exits. The [recovery tests](../../wasm-compiler/src/commonTest/kotlin/io/heapy/kwasm/compiler/ManagedRecoveryTest.kt)
exercise intermediate fuel stops.

The [training trace](README.md#whole-function-versus-the-selected-loop)
selected the same function for both generators. All nine policies
balanced at 5,141,680 fuel and agreed on [individual sites](results/enclosing-sites.csv)
across hosts. The shared child completed 15,450 calls, charging 138,918
units already included in the caller's work.

| [Policy](results/enclosing-calls.csv) | Entries | Paid in compiled code | Exits |
|---|---:|---:|---:|
| Loop, direct call dispatched | 30,865 | 1,761,268 | 30,860 |
| Loop, shared child | 15,415 | 1,915,636 | 15,410 |
| Function, direct call dispatched | 30,865 | 2,547,234 | 15,454 |
| Function, shared or inline child | 15,415 | 2,701,602 | 4 |

The remaining four exits were typed calls. Extending the region grew
the managed register program from 800 to 2,116 bytes. With a shared child
the generated Kotlin grew from 20,461 to 31,232 characters. The echo
export did no paid work in this function. That makes its first call a
check on the cost of choosing the wrong region.

[Allocations](results/enclosing-allocations.csv) on the same suite distinguish
the choice of execution path from the width of the region. All seven generated
policies used 793,168 JVM bytes and 69,801 Native objects per warm export.
The VM used 792,352 bytes and 100,697 objects. Indexed reads used 1,768,384
bytes and 65,126 objects. Moving the boundary explains none of the JVM
excess in the indexed path. These figures apply to the build before the local
slot change. Each [process](results/enclosing-allocation-processes.csv) kept
all five probes, two processes per host and policy. Live guest storage stayed
at 386,846 bytes throughout.

### When a larger region saves time

[Eight pairs](results/enclosing-steady.csv) timed the complete unmodified
Kotlin/WASI suite with counters disabled. [Cold traces](results/enclosing-steady-coverage.csv)
include the initializer, so they charge 5,306,585 units. Compiled work
agrees with the warmed traces above. None of the [160 launches](results/enclosing-steady-processes.csv)
exceeded both delay thresholds. The load at launch ranged from 10.3
to 19.8. Each time compares with the VM in the same build.

| Path | JVM warm [95%] | Native warm [95%] | Process instructions, JVM / Native |
|---|---:|---:|---:|
| Indexed reads in VM | −24.1% [−32.6, −14.4] | −16.1% [−25.2, −5.8] | −10.1% / −17.9% |
| Loop, shared child | −14.0% [−32.0, +8.6] | −9.0% [−21.4, +5.4] | −5.0% / −8.2% |
| Function, managed registers | −11.1% [−33.2, +18.4] | −18.3% [−31.0, −3.3] | −4.3% / −16.0% |
| Function, dispatcher | −28.8% [−41.3, −13.7] | −18.7% [−27.6, −8.7] | −10.5% / −20.6% |
| Function, shared child | −33.5% [−48.5, −14.1] | −23.3% [−35.3, −9.2] | −13.5% / −26.4% |
| Function, inline child | −31.0% [−47.1, −10.0] | −27.9% [−42.1, −10.2] | −13.0% / −26.5% |

Changing only the boundary with the shared child saved 22.6% [4.0, 37.6]
on JVM and 15.7% [9.4, 21.6] on Native. Grouping adjacent rounds kept
the Native gain and widened the JVM interval to [−45.4, +9.6]. With
the same direct call dispatched in both AOT variants, extending the
region saved 24.3% and 16.4% respectively. Both survived grouping.
For this function, covering the prologue and early returns matters even
if the child cannot be compiled.

[Against both VMs](results/enclosing-steady-impact.csv) the dispatcher
case also retained a warm gain after grouping. During a whole process
it saved 9.8% [1.4, 17.5] on JVM and 19.8% [6.8, 30.9] on Native versus
off. Shared code saved 23.3% [8.5, 35.8] per process on Native. On JVM
its process interval includes a slowdown, and peak RSS rose 8.1% [4.1, 12.2].
The paired warm differences between sharing and using just indexed reads
were −12.4% [−26.3, +4.1] on JVM and −8.6% [−22.8, +8.1] on Native.
These runs support extending an existing AOT region. They do not establish
a reason to ship a compiler solely for this call.

### Reusing the compiled caller

The [eight-pair lifetime comparison](results/enclosing-reuse.csv)
includes decoding, binding and the first call. Each of the [112 processes](results/enclosing-reuse-processes.csv)
ran through 64 suite invocations with no intervening reset. None exceeded
both delay thresholds. The [coverage check](results/enclosing-reuse-coverage.csv)
ran separately. Percentages compare cumulative time through 64 calls
with the same-build VM. The [threshold](results/enclosing-reuse-crossover.csv)
uses both VMs and opposite-order blocks. A dash means no threshold
was established within these samples.

| Path | JVM time [95%] | JVM from | Native time [95%] | Native from |
|---|---:|---:|---:|---:|
| Indexed reads | −11.2% [−21.5, +0.3] | — | −14.4% [−18.8, −9.7] | 4 |
| Loop with shared child | −2.3% [−16.9, +14.9] | — | +0.4% [−8.3, +10.0] | — |
| Function, managed registers | −7.2% [−17.4, +4.2] | — | −15.8% [−29.1, −0.1] | 64 |
| Function, shared child | −18.8% [−30.9, −4.5] | — | −26.7% [−39.2, −11.7] | 2 |
| Function, inline child | −23.8% [−37.8, −6.6] | — | −25.4% [−31.1, −19.3] | 8 |

On JVM the [last 32 calls](results/enclosing-reuse-warmup.csv) averaged
33.3% less time with a shared child and 41.3% less with an inline child.
After grouping rounds, the cumulative intervals at 64 calls extended
to +7.6% and +11.2% respectively versus off. Keep the opt-in boundary
on JVM. A long warm batch alone cannot settle the cost of a new instance.

On Native, including process startup and teardown, the shared function
saved 26.8% [11.8, 39.2] versus off and 27.4% [16.3, 37.0] versus the
original. The inline function also beat indexed reads at 64 calls by
12.9% [6.2, 19.2], with an opposite-order interval of [−18.3, −7.2].
The 32-call result was still inconclusive against indexed reads. At 64
calls the two link strategies differ by +1.8% [−10.9, +16.3]. Prefer
sharing for this recurring export in a prebuilt host. Keep bounded
inlining available. For a minimal host, indexed reads need no generated
registry. These thresholds exclude the [host build](../module-study/MODULES.md#paying-for-a-build).

### Applying the same selection to Echo

[Eight more pairs](results/enclosing-echo.csv) ran a different export
of the very same module. All [separate traces](results/enclosing-echo-coverage.csv)
spent 442,768 units with **zero** compiled entries. Installing the shared
function still increased process instructions by 2.1% [1.7, 2.5] on JVM
and 9.9% [9.7, 10.1] on Native, close to the earlier loop-only control.
The managed register version cost 2.1% and 10.0%. The common cost includes
preparation and looking for compiled entries when dispatching calls.

The warm-time changes for sharing were +4.7% [−12.4, +25.1] and +11.6%
[−7.4, +34.6]. [One JVM launch](results/enclosing-echo-processes.csv)
exceeded both delay thresholds and is included. [Neither first nor warm
time](results/enclosing-echo-impact.csv) established a saving for indexed
reads against the same-build VM either. The latter saved 4.9% and 9.6%
of instructions. Keep the Echo host in the VM. Matching the module
hash is necessary for linking, but the choice to install code also
depends on the requested export and its expected lifetime.

### Size after linking

We [linked one Kotlin registry at a time](README.md#size-of-an-isolated-registry)
into the module-study host. The baseline was 19,907,229 bytes for the
JVM classes and libraries, 5,665,776 for the macOS ARM64 executable.
All [15 registry pairs](results/registry-sizes.csv) reproduced the
first-call result and fuel on both hosts, including the number of
entries, exits and units charged to compiled code in separate traces.
These are package deltas, in bytes. Both CoreMark sites are enabled.

| Guest | Host | Dispatcher | Shared | Inline |
|---|---|---:|---:|---:|
| CoreMark | JVM | 43,466 | 63,668 | 90,053 |
| CoreMark | Native | 114,560 | 148,976 | 165,328 |
| Scroll | JVM | 17,071 | 22,483 | 25,877 |
| Scroll | Native | 60,896 | 62,048 | 61,888 |
| Kotlin/WASI function | JVM | 17,522 | 22,150 | 24,533 |
| Kotlin/WASI function | Native | 99,440 | 117,264 | 117,392 |

Sharing the CoreMark children saves 26,385 bytes on JVM and 16,352 on
Native relative to inlining. For scroll and Kotlin/WASI, Native package
sizes differ by at most 160 bytes between the two linkage choices.
On Kotlin/WASI, extending the shared region from the loop to its caller
costs 3,655 bytes on JVM and 16,800 on Native. That removes 15,406 exits. The [lifetime comparison](#reusing-the-compiled-caller)
shows how many calls were needed for the larger region to save time.

### CoreMark and finite fuel

[Four pairs](results/edge-core.csv) per host compared the same module
with each policy disabled and enabled in [232 processes](results/edge-core-processes.csv). These are paired geometric changes
against the VM in the same build. Time is the complete warm guest call.
Instructions cover each process, including startup and warmup. This
series predates the entry allocation fix below.

| Policy | JVM time | JVM instructions | Native time | Native instructions |
|---|---:|---:|---:|---:|
| Terminal projection | −3% | −7% | +4% | −18% |
| Share one child | −5% | −15% | −19% | −25% |
| Both sites, terminal, dispatcher | +1% | −26% | −27% | −33% |
| Both sites, terminal, inline | −8% | −27% | −63% | −58% |
| Both sites, terminal, shared | −21% | −35% | −67% | −58% |
| Same shared policy with fuel¹ | −55% | −36% | −65% | −56% |
| Chasm | −24% | −50% | −34% | −45% |

¹ Compared with the correspondingly metered VM. Chasm was measured
only without fuel. On Native the 95% intervals for the shared policy
were [−82%, −37%] without fuel and [−69%, −62%] with fuel. Against
Chasm the warm change was −50% [−68%, −22%]. On JVM the unmetered
comparison with Chasm was +4% [−27%, +49%], while setup plus first
call cost +86% [+6%, +229%]. The interval against the VM also crosses
zero on unmetered JVM. With fuel it was [−73%, −28%] for the warm
call and [−53%, +20%] for the first.

The two reduced retry policies saved transitions on these edges but
increased Native process instructions from 22.61 to 22.98 and 23.60
billion. JVM instruction costs also rose slightly. Keep retry after
progress. Terminal projection alone improves instruction count much
more consistently than elapsed time. The combined result motivates
targeted shared children with a bounded fallback.

### Code budget with counters disabled

The [eight-pair run](results/link-budget.csv) used the same two CoreMark
sites with terminal projection in every generated variant. The VM row
in that binary had both features off. [Separate traces](results/link-budget-coverage.csv)
confirmed 29,088,787 paid units, 10,600 compiled entries and 7,000 exits
for either way of linking the children. The table shows the shared form
versus the same-build VM. First includes decode and setup. Process includes
startup, warm-up, all calls and teardown. Static compilation and linking
the host occur before launch.

| Host and mode | First [95%] | Warm [95%] | Process [95%] |
|---|---:|---:|---:|
| JVM | +4.2% [−11.1, +22.1] | −41.3% [−50.4, −30.5] | −19.7% [−29.3, −8.7] |
| JVM, fuel | −10.1% [−21.8, +3.3] | −47.4% [−53.8, −40.2] | −30.4% [−37.1, −22.9] |
| Native | −59.8% [−71.3, −43.7] | −60.2% [−65.9, −53.6] | −60.8% [−66.1, −54.8] |
| Native, fuel | −57.3% [−67.2, −44.3] | −59.9% [−63.5, −55.9] | −59.5% [−62.7, −55.9] |

All four warm intervals stayed below zero against the original VM and
against the VM with the feature disabled, including [opposite-order
blocks](results/link-budget-impact.csv). The [240 launches](results/link-budget-processes.csv)
had a load ceiling of 20, observed 13.69–19.98 on JVM and 12.04–19.95 on
Native. Seventeen launches exceeded both delay thresholds, all without fuel.

Without fuel, sharing beat the generated dispatcher by 19.2% [7.0, 29.8]
on JVM and 40.0% [33.0, 46.2] on Native in steady state. Against inlining
the warm difference was −20.7% [−34.4, −4.2] on JVM and +5.2%
[−8.4, +20.8] on Native. Sharing produced the smaller package on both.
At the 64-instruction limit the rejected children returned to dispatch.
Falling back to shared code recovered the full-budget benefits. All eight
warm intervals for [identical generated bodies](README.md#linking-both-edges)
included zero. Prefer shared code at these sites and keep the hard limits.

Chasm ran without fuel. Against Chasm the shared form on Native saved
36.2% [30.7, 41.3] warm and 37.2% [32.8, 41.4] per process, with 35.3%
[34.8, 35.8] more peak RSS. On JVM it changed warm time by +5.8%
[−10.2, +24.6] and cost 50.6% more [32.0, 71.8] per process.

### Paying for setup over successive calls

The [reuse run](results/link-reuse.csv) started each of [128 processes](results/link-reuse-processes.csv)
with decoding and binding, then timed the same guest through 1, 2, 4, 8
and 16 calls. There was no untimed warmup. The [threshold](results/link-reuse-crossover.csv)
is the first sampled count at which the entire interval favoured the
generated variant over **both** VMs, provided that result held at all
later samples and after grouping adjacent rounds of opposite order.
This is a bound for an already built host. The last column compares
cumulative time to the same-build VM.

| Host and mode | Shared from | Inline from | Shared through 16 calls [95%] |
|---|---:|---:|---:|
| JVM | 4 | 16 | −24.7% [−28.3, −20.8] |
| JVM, fuel | 4 | 16 | −27.0% [−33.1, −20.4] |
| Native | 1 | 1 | −62.3% [−65.0, −59.5] |
| Native, fuel | 1 | 1 | −59.1% [−61.3, −56.6] |

[The first batch](results/link-reuse-warmup.csv) explains much of the
JVM difference. Inlining added 589 ms on average, or 313 ms with fuel.
Sharing took 157 and 116 ms less on average, though the first-call
advantage did not survive all checks. Including process startup and exit
through 16 calls, sharing saved 22.6% and 24.7% on JVM, 62.3% and 59.0%
on Native. No process exceeded both delay thresholds. Keep sharing as
the first choice for these precompiled edges. A one-shot JVM workload
cannot rely on the steady-state gain.

### Allocation at linked calls

[Two processes per mode](results/linked-allocation-processes.csv) retained
all 260 warmed probes. These builds include the primitive ordinal comparison
below and predate the change to local initialization in the compiler study.
For CoreMark, Native went from 29,889 managed objects in the dispatcher
to 10,467 with either shared or inline calls. The small-budget fallback
also used 10,467. JVM allocation stayed at 14,472 bytes across all five
choices.

On scroll, linking removed 476 Native allocations per invocation, exactly
the number of linked calls. It brought the total to the VM's 1,823 objects.
JVM allocation increased from 66,008 bytes in the VM to 68,744 via the
dispatcher and 69,888 for both linkage choices. Live guest bytes stayed at
177,638. All four [recursion modes](results/linked-allocations.csv) matched
the VM at 1,208 JVM bytes or 31 Native objects per top-level invocation.

### Native entry allocation

The Native disassembly of `CompiledBindings` showed two integer allocations
around the nullable comparison of the active body ordinal and the expected
region root. Comparing two primitive ordinals after checking the body removed
[exactly two objects per committed entry](results/entry-allocations.csv) on
the Kotlin/WASI suite. Entry counts come from the separate [read](results/managed.csv)
and [direct-call](results/edges-calls.csv) traces. For the typed edge,
15,415 entries saved 30,830 objects. VM and indexed controls did not
change. All paths retained 386,846 guest bytes. Both builds used variant C
and identical policies, with only the root comparison changed. Each result
covers two fresh processes and five adjacent-sweep samples per process
[before](results/allocation-processes-box-before.csv) and
[after](results/allocation-processes-box-after.csv), subtracting an empty probe. No collections intervened. Keep the
primitive comparison independent of the tier selection decision.

[Four independent timing pairs](results/entry-time.csv) on macOS ARM64
gave −0.42% process instructions [−0.57%, −0.27%] for `aot-inline`.
The estimate for `typed-inline` was −0.16% [−0.35%, +0.03%], comparable
to the VM control (−0.17%). The warm time intervals for both generated
variants spanned zero. This confirms the allocation saving without
establishing a whole-program speedup. Reproduce in `compare.py` with
`--hosts native --cases kotlin --rounds 4 --policies vm aot-inline typed-inline`,
the build immediately before the primitive comparison as variants `boxed`,
`boxed-aot`, `boxed-typed` in the same policy order, and all three as contrasts.

### Read path after removing transient ranges

[Eight fresh pairs](results/bounds-confirm.csv) on the suite and [four on
each other input](results/bounds-echo.csv) used one build for the VM, indexed
and generated arms. The prior range implementation ran separately as
`ranged`. All rows compare indexed reads with the off policy on identical
bytes. Times cover the entire warmed export. Instructions are for the process.

| Guest | Host | Warm time change [95%] | Instructions [95%] |
|---|---|---:|---:|
| Kotlin/WASI suite | JVM | −12.2% [−29.3, +9.2] | −9.4% [−9.8, −9.1] |
| Kotlin/WASI suite | Native | −27.0% [−41.3, −9.3] | −17.8% [−17.9, −17.8] |
| Echo | JVM | −3.9% [−48.5, +79.5] | −5.1% [−5.5, −4.7] |
| Echo | Native | −5.8% [−14.9, +4.2] | −9.5% [−9.6, −9.5] |
| WAT compilation | JVM | +2.9% [−27.2, +45.4] | −2.2% [−2.4, −2.0] |
| WAT compilation | Native | −6.8% [−24.6, +15.3] | −6.4% [−6.5, −6.3] |

On the Native suite the [process records](results/bounds-confirm-processes.csv)
show 12 of 48 wall times more than 50% and 500 ms above process CPU time.
Keep all observations. The first call changed by −17.5% [−31.1%, −1.2%],
but grouping consecutive forward and reverse rounds widens the interval
to [−37.3%, +8.6%]. Treat cold start as unresolved. Warm time fell in
both launch orders (−34.5% and −18.6%). The block interval is
[−45.3%, −2.6%] against off. Against the original, the warm estimate is
−22.3% [−31.6%, −11.8%], with a block interval of [−34.6%, −7.7%].
The two held-out workloads support the same mechanism. Their time intervals
include a slowdown. Neither the register nor Kotlin inline variants
established a warm-time win in these eight pairs. The range allocation
fix itself saved 0.7% of Native process instructions in the suite
(`ranged` vs current +0.7% [+0.6%, +0.9%]). These runs preceded the type
comparison and call changes.

A separate [compiler plugin comparison](../compiler-plugin/LOCAL-SLOTS.md)
identified one iterator per guest frame on several paths. The shared
initializer now walks the declarations by index. The earlier series retain
their original builds and controls.

## Suspension in a real Kotlin/WASI export

[Producer and receiver](results/checkpoint.csv) each start in a fresh
process. Stop at fuel 2,700,000 including preparation. Compare all
518,277 bytes with a VM image and the exact output prefix. Refill by
16,000,000 and verify the suffix, result and 13,353,348 remaining units.
Every receiver starts with the same image, including VM-only receivers.
The image digest is identical in a [second Native series](results/checkpoint-native.csv)
with a Native producer. The producer total adds setup, execution to the cut
and capture. The receiver total adds setup, restore and the remaining work.
The producer's same-Store continuation is a separate check outside its total.
Process metrics include that check. The four-pair times below compare with
the same binary in VM mode.

| Policy | JVM producer / receiver | Native producer / receiver |
|---|---:|---:|
| VM vs original | −10.3% / −5.4% | −0.5% / +4.6% |
| Indexed | −1.0% / +7.4% | −6.7% / −6.2% |
| Managed register | +7.4% / +8.2% | +2.7% / +3.8% |
| Kotlin AOT | +5.4% / +4.0% | +2.2% / +2.1% |
| AOT with shared direct child | +4.6% / +4.1% | −1.6% / +0.9% |

The register path clearly cost time in both JVM phases. Native indexed
saved time in both phases against off. Only the producer interval also
excluded zero against the original. The apparent Native AOT receiver
regression against the original (+6.9% [+0.6%, +13.5%]) did not reproduce
in 12 independent pairs (+4.1% [−9.4%, +19.7%]). The linked child reduced
Native process instructions by 4.7% before and 3.1% after transfer, yet
the new producer series was slower than off (+8.5% [+0.9%, +16.7%]).
Setup and capture remain part of the serving cost. Leave managed code
optional for persisted functions.

## Do execution counters change the decision?

[Four pairs per host](results/counters.csv) rotated the original
register-only runtime, the candidate VM, its compiled policy and the
corresponding two modes of a second build with built-in execution totals.
Both builds omit the optional profiler during timing. The first also
[guards the built-in totals](counters.patch). [Metered processes](results/counters-coverage.csv)
checked fuel and entry into generated code before the
[120 timing processes](results/counters-processes.csv).
The instruction difference when muting the built-in totals was within
0.5% for all three VM cases and 1.4% for the three compiled cases.
Changing counter updates into branches can itself cost instructions.

| Policy vs VM, both muted | JVM warm time [95%] | Native warm time [95%] | JVM / Native instructions | JVM / Native first call |
|---|---:|---:|---:|---:|
| Kotlin/WASI, shared comparison | −16.9% [−42.9, +21.2] | −11.0% [−23.5, +3.6] | −5.2% / −8.2% | +1.6% / +4.6% |
| CoreMark, both edges shared and terminal | −42.7% [−57.2, −23.2] | −59.5% [−69.4, −46.3] | −34.4% / −57.6% | −8.7% / −58.9% |
| Scroll, shared child | −59.9% [−76.9, −30.4] | −42.6% [−52.8, −30.1] | −33.8% / −46.1% | +0.4% / +27.6% |

Against the original runtime the CoreMark warm interval still overlaps
zero on JVM (−32.8% [−62.8, +21.4]). Native improved by 59.0% [46.6, 68.6].
Scroll improved on both by 55.4% and 38.4% respectively. The first
Native scroll including link took 30.7% longer [19.0, 43.5] against the
original and 27.6% longer [13.9, 43.0] against the muted VM. Kotlin/WASI
had no clear warm gain against the original on either host. These input
differences motivate [pricing individual regions](SELECTION.md).

[Paired costs in time units](results/counters-impact.csv) separate the
change in the VM with the option off from the cost of enabling it.
For Native scroll the first call cost 39.4 ms [17.0, 61.7] more than the
original. The change with the option off accounted for 2.6 ms [−5.8, 11.0],
and enabling the shared child cost 36.8 ms [10.7, 62.8]. Each warm
invocation saved 162 µs [98, 225] against the original. The cumulative
experiment must include the intervening warmup. Dividing first-call
cost by steady savings would assume peak speed from the second call.
On Native Kotlin/WASI, enabling sharing saved an estimated 30.8 ms in
steady state but the candidate VM with it off cost 45.1 ms more.
The net estimate against the original was +14.3 ms [−15.9, +44.5].
All three Kotlin intervals include zero.

See [CPU profiles at fixed sites](SELECTION.md#cpu-profiles-at-fixed-sites)
for the cost of the same regions in the register VM, JVM bytecode and Kotlin AOT.
