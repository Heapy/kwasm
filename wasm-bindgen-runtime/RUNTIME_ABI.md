# kwasm bindgen runtime ABI

`kwasm-bindgen-runtime` adapts the runtime-agnostic `WasmHostInvoker` generated
by `:bindgen-ksp` to a kwasm `Instance`. This transport is internal and
versioned independently from Kotlin source APIs. Version 1 supports host calls
to guest exports through one wasm32 linear memory.

## Required guest memory and function exports

The guest needs one accessible wasm32 memory and three function exports.
A WASI guest exports all four entries:

| Export | WebAssembly type | Ownership |
|---|---|---|
| `memory` | wasm32 memory | Guest-owned; this is the compiler-owned Kotlin/Wasm memory export |
| `__kwasm_bindgen_alloc_v1` | `(i32 size) -> i32 pointer` | Returns a guest allocation owned by the host until `free` |
| `__kwasm_bindgen_free_v1` | `(i32 pointer, i32 size) -> ()` | Releases exactly one previous allocation |
| `__kwasm_bindgen_invoke_v1` | `(i32 requestPointer, i32 requestSize) -> i64` | Consumes the request without taking ownership and returns a distinct result allocation |

Both directions look up the legacy `__kwasm_bindgen_memory_v1` export
first, then `memory`. Kotlin 2.5's `wasmJs` loader instead supplies a
`WebAssembly.Memory`. Bindgen accepts this form only when the instance has
a single memory imported from `intrinsics.memory`. A global with the same
name, a private memory, or a differently named import cannot satisfy that
contract. The embedder is responsible for the other JS-specific imports.

The allocator must trap on failure or return an in-bounds allocation of the
requested size. A dispatch result must not overlap the request allocation.
The adapter validates export kinds and signatures at construction, checks
every range against the current memory size, copies the result, and releases
the result and request in that order. Guest traps and cancellation propagate
unchanged.

Generated Kotlin/Wasm callers request positive sizes. The generated allocator
keeps an allocation live until a matching `free(pointer, size)` succeeds.
A wrong size leaves the original region available for a correct retry.
The generated guest-to-host transport skips those regions when it needs
scratch space. A raw handler returning zero bytes still owns a distinct
address. The host passes the returned pointer and logical size zero to
`free` in the usual release order.

The `i64` dispatch result packs two unsigned wasm32 fields:

- bits 0–31: result pointer;
- bits 32–63: result byte length.

The runtime interprets pointers as unsigned wasm32 addresses, including after
snapshot restore. Request and result buffers must fit in a host byte array,
so individual lengths and capacities are limited to `Int.MAX_VALUE`. Version 1
uses wasm32 pointers even when a host also runs memory64 modules.

## Request envelope

Every multi-byte value is little-endian.

| Offset | Width | Field |
|---:|---:|---|
| 0 | 4 | ASCII magic `KWRQ` |
| 4 | 1 | Runtime ABI version, currently `1` |
| 5 | 1 | Flags, zero |
| 6 | 2 | Reserved, zero |
| 8 | 4 | Boundary wire-name byte length |
| 12 | 4 | Function wire-name byte length |
| 16 | 4 | Argument-message byte length |
| 20 | … | Strict UTF-8 boundary name, strict UTF-8 function name, then argument message |

For typed bindings, arguments and results are complete messages in the
`KWAB` format documented by
[`wasm-bindgen-api/ABI.md`](../wasm-bindgen-api/ABI.md). Keeping routing in the
outer envelope lets a guest expose one stable dispatch function without
encoding arbitrary boundary names into WebAssembly export names.

`WasmGuestRuntimeLimits` bounds boundary names, function names, arguments,
and results before host allocations or copies. Suspend calls queue across all
adapters sharing a `Store`, from allocation through the final free. Cancelling a
queued caller leaves the active guest alone. Nested calls into the same store
and blocking calls on a busy store fail immediately. Dispatch follow-up UI
events after the current call returns.

## Restoring a host-to-guest call

During dispatch, keep the borrowed request intact until return. Capturing a
parked dispatch records the return protocol `kwasm.bindgen.invoke.v1` and two
little-endian u32 values, request pointer and length. Capture during allocation
or release fails. The host's Kotlin continuation and queued calls stay local.

After either `KwasmSnapshot.restore` overload, route a store with
`restoredHostProtocol == KwasmInstanceHostInvoker.PROTOCOL` to
`instance.asBindgenHostInvoker(limits).resume()`. It validates the saved request
under the destination limits before replaying the guest, returns the same
encoded bytes as `invokeSuspend` and releases both allocations. A rejected
request leaves the execution parked for a retry. Once dispatch returns, even
an oversized valid result is released. The raw `Instance.resume()` rejects
adapter-owned executions.

## Generated Kotlin/Wasm guest glue

For `wasmJs` and `wasmWasi` compilations, KSP emits real top-level
`kotlin.wasm.WasmExport` declarations for `alloc`, `free`, and `invoke`.
The compiler and loader provide the memory described above. A generated
`FooGuestExports(implementation).install()` call installs the typed handlers
used by the single routed `invoke` export. The linked binary contract is tested
for both Kotlin/Wasm targets.

Suspend IDL members remain suspend functions in Kotlin source, but version 1
guest dispatch is deliberately blocking-style. The generated registry starts
the suspend handler and requires it to complete in the initial call stack. If
it actually yields, dispatch fails with
`WasmGuestSuspensionNotSupportedException`; silently returning an incomplete
result is never allowed.

## Guest-to-host imports

Generated guest clients default to two raw compiler-recognized imports from
module `kwasm:bindgen/v1`:

| Import | WebAssembly type | Contract |
|---|---|---|
| `begin` | `(i32 requestPointer, i32 requestSize) -> i64` | Reads one `KWRQ` request from the caller's memory, executes the host implementation exactly once, stores its result, and returns an opaque call id in bits 0–31 plus the unsigned result byte length in bits 32–63 |
| `finish` | `(i32 callId, i32 resultPointer, i32 resultCapacity) -> i32` | Copies the pending result into caller memory, consumes it, and returns the exact number of bytes written |

`finish(callId, 0, 0)` cancels and releases a pending result. A legitimate
zero-byte result can use a nonzero pointer and capacity zero. The generated
guest client reserves one byte and passes capacity one, so even address zero
is unambiguous. Any failure in the guest before completion after `begin`
attempts this cancellation.

These imports require caller-instance linear-memory context on the host side;
they do not re-enter the guest allocator.
`KwasmBindgenHostImportRegistry.define(linker)` installs caller-aware
implementations that serialize access to the pending-call table, validate
every caller-memory range, reject unknown ids or capacity mismatches, scope ids
to the originating instance, and consume each result exactly once.

The host validates the request within the exact caller-memory range before
copying arguments. Routing strings and arguments are independent of guest
memory when the binding starts. A full table or insufficient space for an
empty entry rejects `begin` before it invokes the binding. The result size is
only known after invocation. A result that exceeds the byte limits can still
fail at that point, after the handler has run. The entire buffer declared by
`finish` must fit in caller memory. Invalid capacity or range leaves the
result available for a corrected call or explicit cancellation.

Pending results participate in the portable snapshot transaction. Between
`begin` and `finish`, the registry's versioned participant payload contains:

- the opaque positive call id and copied result bytes for every pending call;
- a target-instance caller-association marker for every entry; and
- the next call-id allocation position, preserving wrap/skip sequencing.

Call `registry.attach(instance)` after instantiating a fresh target and before
`KwasmSnapshot.restore`. A fully validated commit rebinds all restored entries
to that exact instance. A different instance cannot finish or cancel them, and
successful `finish` still consumes a result exactly once. Capture includes
only the selected instance's table.

Each instance limits its table with `maxPendingCalls`, individual results with
`request.maxResultBytes`, and its complete encoded representation with
`maxPendingStateBytes` (64 MiB by default, including metadata).
The [store-wide limits](../README.md#store-limits-and-lifecycle) count a
zero-byte result as one entry. They exclude snapshot metadata. The receiving
store applies its own limits alongside any pending results in sibling instances.
Restore checks the incoming count and combined payload size before copying
individual results. Finishing a call or explicitly cancelling it through
`finish(id, 0, 0)` or `registry.cancelPendingCalls(instance)` releases its charge.

Restore parses the entire payload before mutation and rejects bad magic/version/reserved
fields, non-positive or duplicate ids, foreign caller markers, truncated or
trailing data, and any configured-limit violation. The target participant must
have no live pending entries. Because result bytes can contain application
data, snapshot signing and encryption remain the embedder's responsibility.

`Instance.asBindgenHostInvoker()` provides the same adapter on JVM and
Kotlin/Native. Generated suspend functions invoke the runtime directly.
Non-suspending functions use `runBlocking` by default. Call those functions
only on a thread that the guest and its imports can safely block. Use
suspend functions for UI callbacks or pass a custom `WasmBlockingBridge`
to the adapter.
