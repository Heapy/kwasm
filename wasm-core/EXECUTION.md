# Execution and code generation

JVM and Kotlin/Native use the same portable interpreter and register VM.
Hosts may add [compiled regions](../wasm-compiler/README.md) or
[vector kernels](#optional-vector-kernels). The VM requires neither.
The validated module and guest state are sufficient for recovery on either
host. Executable plans are disposable.

## Ownership

| Lifetime | Owner | Data |
| --- | --- | --- |
| Decoded module | `Module` | Frozen instructions and types, body identities, export index, immutable layouts |
| Store | `ExecutionCode` | Bounded plans, IR words, fusions, register programs and reusable scratch |
| Instance | `Instance` | Linked functions, tags, memories, tables, globals and segments |
| Active invocation | `ExecutionStack` | Typed values, locals, guest frames and nested controls |

The same module can execute concurrently in several stores. Resolve bindings
through the active frame. Two modules can have matching body ordinals. Check
body identity on every cache hit. [ExecutionCode](src/wasm/core/ExecutionCode.kt)
defines the budgets and `Store.codeCacheStats()` reports usage. Full caches
fall back to on-demand lowering.

## Current pipeline

The [binary](src/io/heapy/kwasm/binary) package decodes, validates and hashes
modules. [IR](src/io/heapy/kwasm/ir) depends on it. Both compile with just the
Kotlin standard library and kwasm opt-in annotations. Keep linking, coroutine
suspension and mutable execution state on the runtime side of this boundary.

1. Validation checks typed source instructions. The validator and IR share
   [numeric signatures and trap flags](src/io/heapy/kwasm/binary/NumericOperators.kt)
   and [scalar memory widths](src/io/heapy/kwasm/binary/ScalarAccess.kt).
2. [Lowering](src/io/heapy/kwasm/ir/ExecutableBody.kt) keeps one 64-bit word per
   source PC. The low half carries the operation, effects and a 12-bit memory or
   table selector. The high half carries a literal, index or unsigned offset.
   Wide constants and structured payloads borrow the frozen source at that PC.
   A memory offset wider than 32 bits or a selector wider than 12 exits to
   single-step execution **before** charging or changing the stack.
3. [Dispatch](src/wasm/core/Interpreter.kt) uses the same operation handlers
   for cached words, uncached bodies and single stepping. A custom cost table
   steps once per source instruction. The outer coroutine handles suspension.
   A call or an exception can replace the active body even when pooled frame
   identity stays the same. Redispatch from the live stack after either transfer.
4. [Fusion](src/io/heapy/kwasm/ir/Fusion.kt) groups adjacent words. Keep
   every source PC enterable. Do not start a group across the next poll or
   without space for its transient operands. Report a fault at its member PC
   and charge only the prefix through that instruction. Field paths follow
   the current references through `struct.get` and `ref.cast`. Publish only
   the last field. Retry from `local.get` on a null receiver or a failed cast.
5. [Inlining](src/io/heapy/kwasm/ir/InlinePlan.kt) recognizes a complete
   path with one transient operand and no observable writes. The path can
   return an argument, a global, a field or an array length. A zero global
   can select an early return. A null field can skip a slow arm. Read the
   current value on every invocation. A failed cast or null receiver needs
   the callee's trap PC.

   A guarded field read can use two local getters. Resolve only single-field
   projections with one parameter, one result and no declared locals.
   Reserve capacity for both the outer call and one getter. Check signals
   at both calls before committing, charge both bodies including explicit
   returns and renew the countdown at the last call. A pending signal or a
   short fuel slice keeps the original frames and checkpoints.
6. [Scalar lowering](src/io/heapy/kwasm/ir/ScalarLowering.kt) builds a
   bounded [graph](src/io/heapy/kwasm/ir/ScalarGraph.kt) for numeric and vector
   functions and isolated loops. The common passes produce SSA definitions,
   source positions, physical aliases and last uses. The register backend
   consumes this graph and discards it after encoding. The backend decides
   which short functions merit a plan. Pure arithmetic chains, loops,
   recursion and guarded returns can repay setup even in a short body.
   [Admission](src/wasm/core/RegisterSpecializer.kt) charges code, source
   positions and the largest shared scratch space to the store. Custom costs
   and listeners keep execution in the interpreter. With NaN canonicalization
   enabled, a scalar floating-point operand forces fallback even when
   folding would erase it. Vector arithmetic uses the same canonicalization
   and deterministic Relaxed SIMD kernels as the interpreter.

## SSA and register execution

[SSA construction](src/io/heapy/kwasm/ir/ScalarSsa.kt) names each definition
and passes the live frame prefix as block arguments. Forward edges keep a name
only when all preceding definitions agree. Loop headers give fresh names to
arguments and locals written on any path back to the header. Other locals
keep their incoming definitions.

A single SSA name and one validated slot identify all 128 bits of a vector.
Resolve up to three input names and registers before binding the output.
The instruction at the source PC owns the immutable literal, shuffle mask,
lane or memory descriptor. Preserve a potentially faulting load even when
its result is dead. Its recovery map names the original operands, including
any aliases to locals.

Plans with direct memory operations require contiguous wasm32 memory zero.
Check that condition at every entry before consuming operands. A successful
growth can switch the instance to [paged storage](src/wasm/core/PagedMemory.kt).
The interpreter handles that case and memory64 with 64-bit bounds checks.

A stack operand may share a local's register until that local changes. Keep
the original read if both versions are live. Reuse an arithmetic expression
only while its inputs and its result register still name the same values.
Commutative integer expressions use the same lookup key in both operand
orders. Simplify `i32` and `i64` identities at their full width and mask
shift counts as in Wasm. A left-hand `i32` literal can move to the immediate
slot by reversing an ordered comparison. A backedge still recovers the
original operands at the source PC.
Keep loads, stores, calls and potentially trapping operations in source order,
even when the result of an expression or a `select` is known. Fold pure
wide operations with the [same arithmetic](src/io/heapy/kwasm/ir/WideNumeric.kt)
as the interpreter. Leave floating-point NaN results for the executing host.

In nonrecursive loops, register operands with identical constant bits can
share a slot above the guest peak. Initialize these slots once at plan
entry and skip the initializers on every backedge. Each original use still
costs fuel. Recovery maps can read these slots until the plan exits.

For code generation, [scalarFlow](src/io/heapy/kwasm/ir/ScalarFlow.kt)
uses the same SSA with explicit call boundaries. The [control-flow pass](src/io/heapy/kwasm/ir/ControlFlow.kt)
splits at labels and transfers, discards unreachable rows and computes
immediate dominators in source order. Every backward edge targets an
enclosing loop header. Union the predecessor walks from all latches up to
that header. Propagate live block arguments backwards to a fixed point,
applying the parallel copies for each edge independently. Check logical
label types even for dropped values. At a poll or trap the recovery tuple
describes the stack before the source operation, including its predicate.
No block graph is retained by the register VM.

Remove redundant copies and dead results before relocating labels. At a
forward branch keep locals live on either path. Keep the full frame at a
possible exit. Source offsets include eliminated instructions.
The [encoder](src/io/heapy/kwasm/ir/RegisterEncoding.kt)
uses three 32-bit words per row. A parallel `LongArray` holds the source PC,
height, two cost offsets and the index of the operand map in the code
buffer. Scope references stay in a separate array. A table choice packs a
target and a signed countdown adjustment. Optional per-edge copies
move label arguments only on the taken path, after checking for a pending
pause. Branches may enter only the first operation of a fused group.

The [register schedules](src/io/heapy/kwasm/ir/RegisterChains.kt) run after
the common passes and baseline fusions. The default enables additional
superinstructions and leaves the accumulator off. An adjacent use must read the same
SSA name and physical slot for the last time, within one control scope and
without another incoming edge. Combine two pure i32 operations or up to
three wide operations in the original operand order. Wide chains use the
literal word for a third register operation. Keep every floating-point
rounding step. Two dependent loads through an `i32` pointer or a load and
its pure consumer can also share a row. A zero-offset load with a pure
consumer can supply either outer operand of a separate wide chain.
If the opcodes fit in bytes, all five operations can share one row.
A full `v128.load` can supply the last input to an adjacent pure operation
with one to three vector inputs and a vector result. The scheduler checks
the name, register, last use, enclosing scope, source PC and entry edges.
The group keeps the load's recovery map. The arithmetic kernel receives
its inputs in source order. Set `-Pkwasm.vectorFusion=false` to disable
only this pattern without changing the SSA graph or scalar schedule.

Write only the final result. On a fault, replay from the first load with the original address,
stack and countdown. For a local copy followed by a conditional backedge,
perform the copy before the poll and recover at the original branch PC.
In the accumulator builds, forward remaining arithmetic edges through one unboxed accumulator,
including edges between fused groups. No checkpoint, exception, call,
branch or recovery map can observe that accumulator. See the
[four build variants](../benchmarks/REGISTER_STUDY.md).

The [VM](src/wasm/core/RegisterExecution.kt) keeps low words in one bank and
adds a high bank for mixed `i32`, `i64`, `f32` and `f64` programs. Vector
plans reserve two additional banks per frame. The store charges all four
before allocating scratch. Moves, branch arguments, returns and publication
carry both halves. Guest limits use the original operand peak even if allocation removed every
temporary. A single function result returns in register zero. Multiple results
follow the locals. An isolated loop takes its parameters and returns its
results above the locals, writes locals back and leaves the outer stack
prefix untouched. A plan may skip reference locals that only the interpreter
touches. Those slots stay in the guest frame, including on a slow exit.
Self-calls require numeric or vector locals and a single result.
They share a bounded stack of return PCs and result registers.

For numeric globals, the encoder assigns a slot after the loop constants
and lowers each access to a move. One word per binding at the end of the
code buffer identifies the global and whether the plan can write it. Read
the active instance on entry. Publish changes before every exit, preserving
floating-point bits. Self-calls, a full register file or aliased global
imports require fallback. This keeps instance data out of shared plans.

Non-tail guest calls can run an inline plan or a cached, acyclic register
function without memory accesses or global writes directly on the caller's
arguments. The call still polls and checks frame and local limits. The original operand
peak must fit and the whole callee must finish before the next checkpoint.
Keep the arguments and countdown unchanged until success. A failed guard
or arithmetic trap retries from entry with a real frame. Listeners and
custom costs always see the ordinary call.

Before planning in a fresh Store, `enableIndexedAccess()` opts into
[guarded array reads](src/io/heapy/kwasm/ir/IndexedAccess.kt).
`enableIndexedAccess(stores = true)` also admits one terminal `array.set`
in the outer callee. The payload must be the original third argument.
Only no-ops and the final return can follow a write. The
[commit path](src/wasm/core/IndexedAccessExecution.kt) checks all casts,
bounds, branch conditions, nested limits and the fuel slice before touching
the cell. Guard failure leaves the complete call for the VM. On success
the write finishes the callee without another exit or poll. Compiled
managed calls retain the read-only restriction. Both VM options are
experimental and absent from snapshots. See the [timings](../benchmarks/compiler-plugin/RESULTS.md).

With `enableTerminalExits()`, build the full CFG before removing any
call continuation. Require a backedge and walk backwards from the loop
header. A dispatching call in that set prevents admission. Cut the other
paths at the first call, preserving continuations with another predecessor.
A terminal return or outer branch leaves its arguments for the VM.
Resume with the correct globals, live operands and unpaid PC. Retry only
after a paid branch has selected its label arguments and the dispatcher
has reloaded the current control. A popped frame can be reused immediately.

Unit-cost fuel uses the source offsets. Enter only if the current slice
can cover the planned region. At a call or backedge, commit the
executed prefix only when the next slice can also cover the chain of
returns. Until the owner settles the burn, external refills can only
increase the balance. A previously observed balance can therefore cover
several full slices. Recheck it before a short slice and invalidate it on
settlement or restore. If a slice is too short, restore the pre-transfer
PC and let the interpreter reach the first unpaid instruction. A pending
signal takes the same exit.

After a pause or snapshot restore, execute from the saved PC. For each
loop active in the top frame, reconsider register execution once on its
first taken backedge, after the label arguments and poll have completed.
A suspension at that boundary can reenter at PC zero immediately, including
after restoring an empty code cache. A short refill can still force single stepping. A later pause grants a
new attempt. This hint belongs to the running control and is never saved.

At a slow exit, restore the caller chain and reconstruct live operands from
registers before reusing scratch. Mixed plans obtain operand tags at exit
sites from the [validator](src/io/heapy/kwasm/ir/RegisterStackMaps.kt).
A fused argument is ready at the call PC. Failed memory accesses and checked
arithmetic leave their inputs intact for replay. An `if` arm ending in a
throw or `unreachable` can exit at its first PC with the condition consumed
and its parameters intact. A function with an early return can also leave
at a subsequent call in the root body. Publish all its arguments before
the interpreter charges and polls the call. With
`-Pkwasm.validatedStackChecks=true`, admission also cross-checks reachable
source positions, control signatures, label argument transfers, operand
types, recovery registers, global bindings and the encoded accumulator data flow.

## State at an execution boundary

[Execution.kt](src/wasm/core/Execution.kt) owns entry, resume, failure and
cleanup. [ExecutionMeter](src/wasm/core/ExecutionMeter.kt) owns the countdown and
unit-cost fuel slices. All tiers must preserve the following observable state.

| Event | Required state |
| --- | --- |
| Retry or pause before execution | PC before the operation, original inputs intact and no charge |
| Fault | Published PC after the failing operation, trace pointing to it, fuel including its cost |
| Fuel exhaustion | Top frame at the unpaid PC, callers pointing to their call sites |
| Taken backedge | Loop PC zero, label arguments at the target stack base, poll after transfer |
| Pending host import | Caller after the call, arguments in the pending record, no results on the caller stack |
| Return | Results above the caller's restored stack base, released locals and controls |

A [source position](src/io/heapy/kwasm/binary/InstructionState.kt) identifies a
function, body and PC. [Stack maps](src/io/heapy/kwasm/ir/StackMaps.kt) expose
operand types, definitely initialized locals, control heights and label types.
Batch sites by function and detach a map only when retaining it. A suspended
caller lacks the result slots the validator assumes after a call.
[Restore validation](src/wasm/core/SnapshotOperands.kt) checks that difference.

Snapshots record source paths and values. Never encode a body identity,
optimized slot, host address, code cache or host stack. Reload a memory's
backing storage and **live** bound after growth, restore or any call that could
perform either operation.

### Lowering a conditional branch

In [StackMapTest](test/wasm/core/StackMapTest.kt), a loop takes an `i32`
parameter and returns an `i64`. The enclosing function keeps an `f32`
below the loop’s stack base. Both `br_if 0` instructions consume an `i32` condition.
The label determines which other values reach the taken successor.

| Branch | Values before the condition | Taken edge | Fallthrough |
| --- | --- | --- | --- |
| Loop PC 1 | `f32 i32` | Keep the loop, pass its `i32` parameter to loop PC 0 and poll | Loop PC 2 |
| Inner block PC 2 | `f32 i64 f64` | Pop the block and pass its `f64` result to loop PC 4 | Block end at PC 3 |

Build a taken edge from the prefix below `stackBase` and the last
`arguments.size` values after removing the condition. Fallthrough keeps
all values except the condition. Check both edges against the destination
maps before allocating slots.

## Compiled functions and loops

The optional [compiler](../wasm-compiler/README.md) consumes the same
validated scalar flow. A [binding](src/wasm/core/CompiledBindings.kt) maps
the current module, function, body and PC to a region. Installation checks
the digest, ABI, target and numeric policy. A mismatch drops the binding.
Execution uses the current instance on every entry. The compiler, its
profiles and generated artifacts are absent from ordinary VM builds.

A pending loop request keeps the enclosing function in the dispatcher
until its threshold. Count only taken branches whose arguments moved to
the label and whose checkpoint completed, including a resumed poll.
A rejected build allows the register VM to take over. An accepted region
receives a store-local [frame](src/wasm/core/CompiledFrame.kt) with primitive
locals followed by the live operand prefix. Recreate nested controls and
the pre-operation tuple on a side exit. Execute the unpaid instruction
before trying another entry at that PC.

A [managed region](src/wasm/core/ManagedFrame.kt) gives each reference slot
a separate strong root. The matching numeric word has no meaning. Keep
the pre-operation tuple until a read, cast or call guard succeeds. On
failure, replay the unpaid instruction with the entire prefix and target.
On success, publish the results before clearing all temporary roots in
`finally`. Each store binds type indices and source instructions to its
own decoded module. Predictions remember only local function indices
and read plans. Always verify the actual defining instance.

A guarded read can traverse local calls only on a bounded read-only path.
Check the casts, branch predicates, array address, nested frame limits
and fuel reservation before committing. A materializing branch, resource
shortage or incompatible target leaves the original call to the VM.
The last nested call renews the slice. Charge its suffix exactly once
at the next checkpoint or exit.

A linked numeric callee has a store-local [scratch area](src/wasm/core/ProcedureScratch.kt).
Validate the child limits and reserve the combined slice before committing
the call. On a side exit publish the caller's live prefix, advance past
the paid call, construct the child frame and replace its initial arguments
with its current locals. Restore the child's pending controls and operands
before dispatching the first unpaid operation. Its charges are part of the
caller region's total. Guest handlers still unwind the real frames.

An installed loop blocks register plans at its own and enclosing headers.
An unrelated sibling can still use its register plan. After a side exit,
the dispatcher executes the first unpaid operation before retrying at a
mapped entry. This includes exits to PC zero. The [delayed retries](../benchmarks/optimizing/REGIONS.md#recursion-and-stack-limits)
removed useful calls after host imports. No retry state needs to survive
restoration in a VM without compiled bindings.

[Counted kernels](src/wasm/core/CompiledLoop.kt) reserve a bounded number
of iterations. Each successful intermediate poll pays one iteration and
renews the interval. An interrupt or short fuel balance leaves the last
branch to source execution. The final fallthrough pays its full cost
without a poll. Observe `compiledStats()` on a parked store to distinguish
successful entries, completions, exits, backedges and refused attempts.

## Optional vector kernels

The register VM is the default. Before planning, a host can install an
expression compiler with `Store.installVectorCompiler` or a loop compiler
with `Store.installVectorLoops`. The latter defaults to the portable
[Kotlin implementation](src/wasm/core/VectorLoopExecution.kt).

For platform kernels, enable `-Pkwasm.vector=true` and add
`implementation(project(":vector"))` to the host. On JDK 17 launch
with `--add-modules=jdk.incubator.vector`. Native selects NEON on ARM64
and the highest supported SSE2, SSE4.1 or AVX2 implementation on x64.
Android uses the portable implementation in `:core`. The [platform
library](../wasm-vector/) has no dependency on the study's code generators.

```kotlin
import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.vector.installPlatformVectorLoops

@OptIn(ExperimentalKwasmApi::class, InternalKwasmApi::class)
fun mixerStore() = Store().apply {
    installPlatformVectorLoops()
}
```

Install on each new store before instantiation or restore so a start
function also uses the compiler. To restrict compilation, pass `estimate` and
`cacheLimitBytes` as described in [tier selection](#profiling-and-tier-selection).

The [scheduler](src/io/heapy/kwasm/ir/VectorKernel.kt) recognizes two
`v128.load` operations, one `i32x4.add/sub/mul` and a `v128.store` at fixed
displacements from one i32 local. All intermediate vectors die inside the
expression. A failed bound check returns to the first load's source map
with the remaining instructions unpaid.

The [loop matcher](src/io/heapy/kwasm/ir/VectorLoop.kt) accepts an empty
loop signature, a single entry, a step of 16 on that local and a trailing
unsigned less-than test with `br_if 0`. It also accepts a vector copy or
constant fill in place of arithmetic. The stack prefix and other locals
are invariant. With one contiguous wasm32 memory, round the unsigned
distance up to at least one full vector, then check the exclusive end plus
the largest displacement against the live byte size using Long arithmetic.
Failure leaves the entire loop to ordinary execution from the first effect.
On success complete every read before the corresponding write and preserve
iteration order. Forward overlap and a partially written prefix on a late
trap make substitution of Wasm bulk operations unsound.

The trusted leaf receives the current buffer, first base and exclusive end.
It returns the next base, so `(next - start) / 16` stores completed and
`next < end` identifies an interrupted run. Poll only between iterations.
A successful poll commits a taken backedge and its fuel slice. A failed
poll leaves the branch unpaid. In both cases the VM runs the last completed
iteration's increment, comparison and branch from the original schedule.
A short slice runs at source PCs. Listeners and custom costs retain stepping.
A foreign unmetered loop can use a separate interrupt latch per store.
Clear the latch before reading pending signals, check it on each taken edge,
then let the VM recheck authoritative state on return.

A leaf cannot suspend, call guest code or retain a pointer. Native pins the
guest array only during the call. Recheck storage on every entry after a
host call, growth or restore. Paged memory takes the interpreter path.
Only guest state crosses the [snapshot boundary](#state-at-an-execution-boundary).

### Profiling and tier selection

Enable `Store.enableProfiling()` before execution. Inspect
`executionProfile()` while parked for guest function entries, taken
backedges, register exits, admission failures, checks and kernel traffic.
Rejections count failed attempts. A rejected tier can still enter another
tier, and a planned handoff to the interpreter needs no failed guard.
`functionProfile` counts calls and backedges by function body across
instances in this store, including inlined getters. The first 16,384
functions have individual counters. Later ones count only toward totals.
Per-access VM traffic requires `traceVectorMemory = true`. Keep it out
of timing runs.

An optional [TierEstimator](src/wasm/core/ExecutionProfile.kt) receives
the module, function index and operation shape during planning. The
[admission tests](test/wasm/core/VectorKernelTest.kt) use a parked store's
function counts to distinguish hot and cold uses of the same shape.
A binding must fit the remaining cache budget and satisfy
`remainingCalls × savingNs > preparationNs`.
A declined loop can still use an installed expression compiler. Returning
null spends no budget. Without an estimate the host explicitly requests
every matching site. A binding reserves 24 words for a loop or 14 for an
expression in `registerKernelBytes`. Backend code caches have their own
limits and must outlive the stores using them. See the [measurements](../benchmarks/vector-study/LOOPS.md)
for workload coverage and the cost of enabling counters.
