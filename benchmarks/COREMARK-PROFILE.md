# Why Chasm leads kwasm on CoreMark

Two regions account for most of the extra time on macOS arm64 Native and
roughly half on the JVM. Both contain direct calls that prevent kwasm from
keeping the enclosing loop in registers. A call on a loop's final exit can
have this cost even when it never runs on a continuing iteration.

## Same work, different execution paths

The [pinned guest](upstreams.lock.json) imports only `env.clock_ms`. It
has no function table. All function numbers below include import 0.
Each invocation runs 100 fixed iterations.

The JVM count probe visited the dispatch sites of both engines in a
separate process. Three successive calls gave the same counts.

| Guest | kwasm register rows | kwasm stack IR steps | Guest calls | Chasm handler invocations |
|---|---:|---:|---:|---:|
| Original | 22,313,140 | 3,881,632 | 174,638 | 29,248,072 |
| Inline scanner | 23,764,340 | 2,652,832 | 72,238 | 30,067,272 |
| Split sort exit | 23,040,489 | 2,553,455 | 174,638 | 29,248,072 |
| Both | 24,491,689 | 1,324,655 | 72,238 | 30,067,272 |

Count one register row at the [opcode switch](../wasm-core/src/wasm/core/RegisterExecution.kt#L475),
one stack step at [IR fetch](../wasm-core/src/wasm/core/Interpreter.kt#L161)
and one handler at each instruction array read in Chasm 2.5.0's
`InterpreterKt.dispatch`. Calls are a subset of stack steps. A single
dispatch can cover several Wasm operations. The two engines do different
work per dispatch, so these counts alone cannot predict runtime.

Chasm keeps the caller and callee in one instruction array. Its linked
call handler already has the frame offsets and entry PC. In kwasm,
[scalar lowering](../wasm-core/src/io/heapy/kwasm/ir/ScalarLowering.kt#L291)
supports self-calls and some early exits. An ordinary call to another
function can disqualify an entire loop. The [stack interpreter](../wasm-core/src/wasm/core/Interpreter.kt#L141)
then moves operands, maintains control frames and [dispatches the call](../wasm-core/src/wasm/core/GuestCalls.kt#L49).
The callee can still use registers.

### Two diagnostic changes to the guest

1. **Inline scanner.** Two loops in function 7 call function 8 a total of
   102,400 times. Substitute the body at both call sites with fresh locals,
   argument moves and an explicit result block. Stack steps in function 7
   fall from 1,276,800 to 48,000. Chasm executes 819,200 *more* handlers,
   including the explicit zero initializers. Its linked call handler
   ending in `$43` goes from 102,402 calls to 2.
2. **Split sort exit.** The final merge in function 2 ends with a checksum
   loop calling function 12 and a return. Wrap just this suffix in an
   always-taken `if` with an unreachable instruction after the return.
   This triggers kwasm's existing [slow arm](../wasm-core/src/io/heapy/kwasm/ir/ScalarLowering.kt#L396).
   The merge can stay in registers until it exits. Function 2 drops from
   2,296,940 to 968,763 stack steps. Guest call counts and the entire
   Chasm handler histogram are unchanged.

Together these remove 65.9% of stack steps. The first experiment changes
both call overhead and caller coverage. The second isolates coverage
without eliminating calls.

## Timings and hardware counters

Median of four fresh process means, in milliseconds per invocation.
Cycles are millions per invocation from macOS `proc_pid_rusage` during
the measurement window. Each pair of columns lists kwasm first.

| Guest | JVM kwasm | JVM Chasm | JVM cycles | Native kwasm | Native Chasm | Native cycles |
|---|---:|---:|---:|---:|---:|---:|
| Original | 140.03 | 73.07 | 513 / 271 | 211.44 | 126.55 | 760 / 451 |
| Inline scanner | 122.58 | 73.30 | 450 / 268 | 166.90 | 127.67 | 597 / 456 |
| Split sort exit | 125.69 | 76.98 | 455 / 271 | 173.31 | 128.21 | 618 / 452 |
| Both | 109.51 | 74.69 | 401 / 269 | 126.86 | 127.86 | 455 / 457 |

With both changes the kwasm/Chasm ratio moves from 1.92 to 1.47 on JVM
and 1.67 to 0.99 on Native. Native process ranges overlap at 125.6–127.7
and 126.5–132.9 ms. JVM ranges remain separate at 107.6–111.2 and
72.1–75.9 ms. The original JVM kwasm range was 120.1–145.1 ms. The
standalone JVM sort change had one slower pair. Treat the size of that
effect as uncertain.

These are diagnostic workloads. The [engine comparison](../BENCHMARK-RESULTS.md)
continues to use the original bytes. A runtime implementation would also
have to preserve guest PCs, fuel, traps, pause and recovery across calls.

## Where the CPU samples landed

Each sample counts once. For kwasm, classify a stack containing register
execution first, then guest calls, then control and frame management.
The remainder includes stack IR, operand movement and dispatch. For
Chasm, classify by the innermost instruction handler package.

| Engine and workload | Samples | Register execution | Guest calls | Control and frames | Remaining |
|---|---:|---:|---:|---:|---:|
| kwasm JVM original | 22,141 | 54.9% | 3.2% | 9.0% | 32.9% |
| kwasm Native original | 6,219 | 36.6% | 7.5% | 16.6% | 39.3% |
| kwasm JVM both | 12,372 | 78.4% | 1.6% | 5.6% | 14.4% |

| Engine and workload | Samples | Numeric | Memory | Admin incl. jumps and copies | Control | Remaining |
|---|---:|---:|---:|---:|---:|---:|
| Chasm JVM original | 18,028 | 24.6% | 19.9% | 20.4% | 2.4% | 32.7% |
| Chasm Native original | 6,484 | 35.8% | 27.6% | 19.3% | 1.7% | 15.6% |
| Chasm JVM both | 12,061 | 25.3% | 19.8% | 19.7% | 1.0% | 34.2% |

On the combined JVM guest, 14.1% of kwasm samples land at the head of
`runLeaf` (bytecode indices 116–165, row fetch through switch), 7.7%
in `tryAccess`, 2.6% in `tryLoadNumeric` and 6.0% in `getPending`
(exclusive). HotSpot can attribute machine instructions to adjacent
bytecodes. In a separate four-pair check on this guest, switching kwasm
to `CompiledOutEquivalent` moved the median from 107.91 to 102.52 ms.
Polling alone cannot account for the remaining JVM gap. The relative
costs of row decoding, memory operations and remaining stack execution
still need separate experiments.

## Reproduction

Measured 2026-12-21 on Apple M4 Max, macOS 27.2.1, Corretto 17.0.21.1
with `-Xbatch -Xmx1g`, Kotlin/Native 2.5.0 release, Chasm 2.5.0.
The kwasm working tree was based on `db9bc2f` with the local profiling and
vector-loop changes. Profiling counters and vector compilers were disabled.
No fuel, default checkpoints. The same [kwasm](src/commonMain/kotlin/io/heapy/kwasm/benchmarks/ExternalCoreMarkBenchmark.kt)
and [Chasm](src/commonMain/kotlin/io/heapy/kwasm/benchmarks/PinnedChasmBenchmark.kt)
benchmark methods ran in separate processes.

Generate four inputs with WABT 1.0.42. Use a fresh output directory.

```sh
python3 benchmarks/tools/coremark_variants.py "$(scripts/prepare-benchmark-upstreams.sh)" build/coremark-variants
```

Set `KWASM_COREMARK_WASM` to each output in turn. Use
`ExternalCoreMarkBenchmark.coreMarkWasm` and `PinnedChasmBenchmark.coreMark`.
Prepare once, warm up with 10 JVM or 4 Native calls, then time three
batches of four calls. Rotate the four inputs in table order using
0132, 1203, 2310, 3021. Run kwasm first when the zero-based round and
input indices sum to an even number. Run the other engine first otherwise.
All 64 processes checked the score on each call.

The round-tripped control matched the pinned binary byte for byte.
V8 checked score, clock and all memory bytes against the original for
100 calls per variant. Both JVM engines matched V8's 64 KiB after each
of the first three calls on every input.

Profile separately. On JVM use async-profiler 4.6 in CPU mode at 500 µs
and filter to the timed window and stacks containing the driver.
On Native use macOS `sample` for eight seconds at 1 ms after warmup and
keep the main thread. The profiles establish where to experiment. Only
the unprofiled runs above supply elapsed times.
