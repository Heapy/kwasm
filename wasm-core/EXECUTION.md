# Execution and code generation

JVM and Kotlin/Native run the same Kotlin interpreter. No tier emits host code
today. The validated module and guest state are sufficient for recovery on
either host. Executable plans are disposable.

## Ownership

| Lifetime | Owner | Data |
| --- | --- | --- |
| Decoded module | `Module` | Frozen instructions and types, body identities, export index, immutable layouts |
| Store | `ExecutionCode` | Bounded plans, IR words, fusions, slot programs and reusable scratch |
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
   [numeric signatures and trap flags](src/io/heapy/kwasm/binary/NumericOperators.kt).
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
4. [Fusion](src/io/heapy/kwasm/ir/I32Fusion.kt) groups adjacent words. Keep
   every source PC enterable. Do not start a group across the next poll or
   without space for its transient operands. Report a fault at its member PC
   and charge only the prefix through that instruction.
5. A [field reader](src/io/heapy/kwasm/ir/FieldRead.kt) can replace one
   argument with a struct field at a non-tail guest call. The call still polls
   and checks frame and local limits. Its callee must fit before the next
   checkpoint and have no observable intermediate effects. A listener, custom
   costs, a null value or a failed cast require the real frame. Fall back
   before consuming the receiver or charging any callee instruction.
6. The [slot planner](src/io/heapy/kwasm/ir/I32Planner.kt) lowers selected
   `i32` functions and loops using module declarations. [Admission](src/wasm/core/I32Specializer.kt)
   accounts for emitted words and one shared workspace per store. The
   [executor](src/wasm/core/I32Execution.kt) runs without fuel or listeners.
   The inner loop takes scratch arrays, memory, checkpoint state and a depth
   limit. It has no reference to a store or guest frame. Each `br_table` target
   and its signed cost adjustment occupy one word after the instruction rows.
   The return word carries a charge, depth and one-based row. Row zero means
   completion with the result in slot zero or the loop's locals in their slots.
   Other rows identify a resume site and its cost offset. A fused call exits
   after evaluating its argument even when a branch jumped to the start of the row.
   The executor publishes results or reconstructs the complete caller chain,
   controls, locals, operands and countdown before reusing scratch.

With `-Pkwasm.validatedStackChecks=true` the runtime also
[cross-checks](src/io/heapy/kwasm/ir/I32StackMaps.kt) the control path and
operand layout of reachable slot rows against the validator. A standalone
loop leaves any prefix below its entry height in the interpreter. A fused
`local.tee` can supply an omitted branch condition from a local on exit.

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

## Next tier design

Start with a bounded function-local control-flow graph for a measured hot region.
Use the stack map at each entry as its signature. Represent join values as typed
block parameters. A branch supplies the target's label operands, unwinds controls
and keeps the target loop active for a backedge. Preserve source positions for
calls, faults and exits. Keep memory, table, heap, import and checkpoint effects
in source order. The current trap flag alone cannot prove an operation is pure.

First execute the graph through a portable slot backend. Compare it with
single stepping on results, trap PCs, fuel, cancellation, pause points and
snapshot replay. Reuse this contract for an optional JVM code generator and
a separate Native backend where the host permits executable code. Every
unsupported target or region keeps the interpreter. Keep host references in
traceable slots across calls.

Promote a region only when savings cover compilation, code size and exit costs.
Measure cold CLI runs, alternating plugin stores, UI import traffic and suspended
server invocations using the [benchmark profiles](../benchmarks/README.md).
