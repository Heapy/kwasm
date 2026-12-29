# Cooperative and parallel Core Threads

The driver compares two ways to run one fixed, race-free worker workload.
The [production scheduler](../../README.md#cooperative-core-threads) has
one executor. The parallel prototype exists only in a patched study build.

## Guest and controls

[CoreMark](https://github.com/eembc/coremark/tree/1f483d5b8316753a742cbf5590caf5bd0a4e4777)
runs its upstream multi-context entry, lists, matrices and state machines.
The [port](port.c) uses the [WASI thread-spawn ABI](https://github.com/WebAssembly/wasi-threads/blob/f8ea03cc0ffbde143415e945497de112f6f9fd53/README.md)
with a positive thread ID and a fresh instance per worker. The child
[entry](entry.s) sets its own stack pointer. The parent starts all workers
and waits for completion. Child modules run their own start function,
including the linker's atomic memory initialization and data drops.
The parent validates each thread ID, the three known first-iteration
CRCs and job ownership. Node workers supply an independent final checksum
for each worker count and iteration count. This is a fixed-work host
comparison. There is no CoreMark score.

Use Clang with a wasm32 target, the matching LLD, the pinned wasm-tools,
Node and a JDK 17. Source files are fetched via `gh` at the
[locked commit](../upstreams.lock.json) and verified individually.

```sh
study=benchmarks/threads
work="$PWD/build/threads"
python3 "$study/guest.py" "$work" --llvm "$llvm_bin" --tools "$wasm_tools"
node "$study/reference.mjs" "$work/threads.wasm" > "$work/node.jsonl"
for variant in cooperative trial returned
do
  python3 "$study/measure.py" build "$work" --variant "$variant"
done
python3 "$study/measure.py" run "$work" --java "$JAVA_HOME/bin/java"
python3 "$study/measure.py" run "$work" --java "$JAVA_HOME/bin/java" \
  --series quantum --workers 4 --arms original short long --modes time trace step stop
python3 "$study/measure.py" run "$work" --java "$JAVA_HOME/bin/java" \
  --series confirm --rounds 8 --workers 4 --modes time
python3 "$study/measure.py" run "$work" --java "$JAVA_HOME/bin/java" \
  --series ablate --workers 4 --arms original returned small fair serial parallel \
  --modes trace step alloc time
python3 "$study/measure.py" run "$work" --java "$JAVA_HOME/bin/java" \
  --series fixed --rounds 8 --workers 1 4 --arms serial fair parallel --modes time
python3 "$study/measure.py" run "$work" --java "$JAVA_HOME/bin/java" \
  --series limit --workers 4 --iterations 8 --arms original returned small fair parallel --modes stop
```

All arms take the same Wasm bytes. A pre-Threads VM rejects the input.
[Original](unwind.patch) restores the initial scheduler's exception
at a turn boundary. `off` runs the same scheduler in a binary containing
the parallel trial. `parallel` runs one Store per worker in that binary.
`returned` uses the normal interpreter return at the same turn limit.
Both modes release worker computation after the parent begins its join.
The cooperative driver runs the child module starts before releasing their
entries. The parallel driver runs each start on its worker. Each sample
includes a fresh parent Store, memory, child instantiation, dispatch, joins
and teardown. Decode is timed separately. Reuse covers the immutable
module. All limits are explicit. The initial scheduler uses 4,096 in
`original` and `off`, 128 in `short` and 16,384 in `long`. The current
scheduler uses 4,096 in `returned`, 1,024 in `small`, 16,384 in `fair`
and 16,777,216 in `serial`. Each child in the latter can finish in one
turn. This is safe only when a worker never spins waiting for a peer.

Reports use fresh processes, rotated order and reverse pairs. Relative
changes use paired log ratios with Student 95% intervals. CPU instructions,
process CPU and peak RSS include startup. The timed path runs with unit
fuel and without profiling. The step interpreter and register counts run
separately. Different worker completion orders can skip waits in the join
loop, changing paid work in parallel. The cooperative runs require exact
work agreement. JVM allocation probes sum live threads and reject changes
to the set. Native probes count objects across adjacent GC sweeps. Both
subtract an empty measurement. For a stop trial each measured executor first
runs out of fuel after 524,288 instructions, including startup. The driver
refills it and observes all executors running. Only then does it time
the pause requests through the last acknowledgement and gate release.
It resumes the workers and rechecks the guest result. In parallel the
parent must still be parked in its join after the last worker stops.

## Boundary of the prototype

[Patch](parallel.patch) and [segment](patch/SharedSegment.kt) apply only
to an isolated copy. The segment binds a fixed four-page buffer to
separate memory wrappers. A short lock orders atomics and waiter
registration. Ordinary stores are safe here because stacks and worker
data are disjoint, published before launch and consumed after the atomic
join. Only the parent can wait. Only wait32 with an infinite deadline is
needed. The trial cannot run arbitrary racing guests, grow a shared
buffer, accept borrowed views during execution, collect shared references
or checkpoint a parallel group. Its stop latency covers a known set of
active workers with a stationary parent. A general barrier must also
exclude new starts, account for host imports, timers and notifications,
and prevent a stopped executor from being woken during capture.

## Results and choice of execution model

Apple M4 Max, macOS 27.3.1, Liberica 17.0.21+5 with `-Xbatch`, Kotlin 2.5.0
release Native, Node 24.24.0. The [13,292-byte input](results/guest.json)
matched the [reference](results/node.jsonl) across both hosts. Each time
process performs a first invocation, 12 JVM or three Native warmups and
seven measurements. Use the paired changes within a series. Background
load varied substantially between runs. The [process records](results/)
include load, work and warmup totals. RSS uses bytes.

The [first comparison](results/paired.csv) showed a surprisingly large
Native gain even with only one worker. The [repeat](results/confirm.csv)
with four workers gave −79% JVM and −90% Native warm time against the
initial scheduler. Adding the prototype to the binary and disabling it
changed elapsed time by −1% and −4%, both intervals crossing zero.
[Shortening turns](results/quantum.csv) from 4,096 to 128 increased
Native instructions by 1,701% and JVM by 82%. This identified a major
scheduler cost independent of parallelism.

[Changing only the return path](results/ablate.csv) at 4,096 reduced
Native warm time by 53% [43%, 62%] and process instructions by 50%.
On JVM the time interval was [−30%, +20%], instructions fell by 0.7%.
[Both traces](results/ablate-trace.csv) paid 12,491,522 units, entered
register loops 25,486 times and left them 2,814 times. With regular
returns at 16,384, exits fell to 757. Native allocations dropped from
62,398 to 37,472 objects and JVM live-thread allocations from 1.74 to
1.16 MB per invocation. At 1,024 the same scheduler caused 10,816 exits.

[Eight fresh pairs](results/fixed.csv) compare the improved scheduler
with and without intermediate turns to the same parallel build. Four
workers each complete four iterations. Throughput counts worker iterations
per second. Time and throughput are medians, percentage changes use pairs
against the uninterrupted serial run.

| Host and turns | Warm ms | Iterations/s | Warm change, 95% CI | Peak RSS, MB |
|---|---:|---:|---:|---:|
| JVM serial | 106.8 | 150 | — | 154 |
| JVM 16,384 | 120.7 | 133 | +13% [−3%, +31%] | 152 |
| JVM parallel | 29.5 | 543 | −73% [−78%, −68%] | 167 |
| Native serial | 94.6 | 169 | — | 19 |
| Native 16,384 | 100.9 | 159 | +11% [−5%, +30%] | 20 |
| Native parallel | 33.3 | 481 | −61% [−69%, −52%] | 27 |

Parallel process CPU time rose 26% on JVM and 20% on Native. On JVM the
first invocation after decode was tied [−11%, +12%] and even the one-worker
warm call improved by 38%. That path also changes the executing thread,
dispatch and Store setup. On Native one worker cost 27% more [4%, 55%].
These comparisons do not isolate hardware scaling. The [trial](results/trial.json)
adds 37,015 JVM bytes and 64,576 Native bytes over the [returned](results/returned.json)
driver, including its extra host code. Both sizes include the benchmark.

[Pause measurements](results/limit.csv) used four pairs with eight
iterations per worker. One worker finished before the request in an
extra four-iteration series. We discarded that incomplete stop series.
At 16,384, the median pause was 0.74 ms on JVM and 0.19 ms on Native.
The largest observed delays were 9.10 ms and 0.35 ms respectively.
For four parallel workers these medians were 0.99 and 0.79 ms with
maxima of 233 and 0.91 ms. JVM intervals were too wide to rank pause
latency. These are [observations](results/limit-processes.csv), with
no worst-case guarantee.

Keep cooperative execution behind `threads`. Use a normal return and
16,384 by default for an explicitly scheduled group. Shorter turns are
available for hosts prioritizing handoff between runnable peers. A
checkpoint request and a guest turn have separate limits. Stopping a
Store need not wait for the full turn. All samples specify their own
limit. The [measured build](results/returned.json) preceded the change
to the constructor default.

Keep the parallel prototype confined to this benchmark. Independent
compute workers justify further investigation. A general implementation
needs a shared memory owner, an ordering contract for racing ordinary
loads and stores on each backend, and a grow protocol that retires
buffers only after the last reader. Give each Store a private root set.
A barrier must freeze admissions, imports and wakeups, collect parked
workers and pending events, then serialize each shared owner once.
Desktop bindings and resumable server calls require bounded stop tests
under contention and restore on a single executor before considering
that design for general use. This guest supplies no evidence for running
compiler plugins or CLI commands in parallel.
