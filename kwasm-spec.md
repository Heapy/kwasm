# kwasm — Suspendable WebAssembly Runtime for Kotlin Multiplatform: Implementation Specification

| | |
|---|---|
| **Status** | Draft 0.1 |
| **Date** | 2026-12-20 |
| **Audience** | Runtime implementers, toolchain contributors |
| **Name** | **kwasm** — Maven group `io.heapy.kwasm`, root package `io.heapy.kwasm`, repo `heapy/kwasm` |
| **License** | Apache-2.0 |

---

## 1. Purpose and positioning

kwasm (“the Runtime” throughout this document) is a WebAssembly virtual machine written in Kotlin Multiplatform. It targets fast, predictable execution on JVM and Kotlin/Native, with coroutine-based suspension and portable guest state.

1. **Suspendable execution.** The interpreter loop is a `suspend` function operating on heap-allocated frames. Host imports may be `suspend` functions; guest execution parks instead of blocking a thread.
2. **Structured concurrency.** Instance lifetime, cancellation, and deadlines integrate with `kotlinx.coroutines` (`Job`, `CoroutineScope`, `withTimeout`) as first-class citizens, not wrappers.
3. **Snapshot / durable execution.** Because the guest stack is an ordinary data structure, a suspended instance can be serialized, persisted, migrated across processes *and platforms* (server JVM ↔ iOS device), and resumed.
4. **Kotlin-on-both-sides toolchain.** A shared Kotlin interface in `commonMain` acts as the IDL; KSP generates both host bindings (for this Runtime) and guest bindings (for the Kotlin/Wasm compilation target).

Evaluate conformance, startup, throughput, memory use, host calls and recovery against four intended workloads. These are compiler plugins and compiler workloads, dynamic native UI with explicit host bindings, stateful server functions, and Wasm scripts in a Kotlin/Native CLI. Support for each workload needs its own execution evidence.

The project is experimental. Change APIs and snapshot formats whenever doing so improves the result. Portability applies to targets running the same revision.

## 2. Normative language

The key words MUST, MUST NOT, REQUIRED, SHALL, SHOULD, SHOULD NOT, MAY, and OPTIONAL in this document are to be interpreted as described in [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119) and [RFC 8174](https://www.rfc-editor.org/rfc/rfc8174).

Requirements carry stable identifiers (`[EXEC-3]`, `[SNAP-5]`, …) for traceability from tests and issues.

## 3. Scope

### 3.1 Specification baseline

Implement the [WebAssembly Core 3.0 rules](https://webassembly.github.io/spec/core/).
Pin the [test suite and reference interpreter](https://github.com/WebAssembly/spec/tree/9d36019973201a19f9c9ebb0f10828b2fe2374aa) to `wg-3.0`.
The [conformance report](wasm-tck/CORE-3.0.md) maps rules to implementation and evidence.

### 3.2 Feature matrix

| Feature | Level | Notes | Design doc |
|---|---|---|---|
| Wasm 1.0/2.0 core (numeric, control, memory, tables, multi-value, reference types, bulk memory, sign-ext, non-trapping conversions, mutable globals) | **MUST** | Full semantics | Core spec |
| Fixed-width SIMD `v128` (part of 2.0) | **MUST** | All 236 assigned instructions, one logical slot per vector, little-endian lanes and raw-bit snapshot storage. | Core spec §SIMD |
| Garbage collection (struct/array/i31, subtyping) | **MUST** | Required for Kotlin/Wasm guests | <https://github.com/WebAssembly/gc/blob/main/proposals/gc/MVP.md> |
| Typed function references | **MUST** | Prerequisite of GC | <https://github.com/WebAssembly/function-references> |
| Exception handling — standardized (`exnref`, `try_table`, `throw_ref`) | **MUST** | | <https://github.com/WebAssembly/exception-handling> |
| Exception handling — legacy (`try`/`catch`/`delegate`) | **MUST** | Compatibility extension for the [Kotlin/Wasm matrix](wasm-bindgen-runtime/KOTLIN_WASM_COMPATIBILITY.md) | same repo, `legacy/` docs |
| Tail calls | **MUST** | Replace the current frame and release its locals | <https://github.com/WebAssembly/tail-call> |
| Extended constant expressions | **MUST** | | <https://github.com/WebAssembly/extended-const> |
| Multiple memories | **MUST** | | <https://github.com/WebAssembly/multi-memory> |
| Branch hinting | **MUST (parse & ignore)** | Hints carry no semantics for an interpreter | <https://github.com/WebAssembly/branch-hinting> |
| Memory64 and Table64 (`i64` address type) | **MUST** | Use the selected index width for validation, imports and execution. Runtime allocation limits apply independently. | Core spec |
| Relaxed SIMD | **MUST** | All 20 operations use the deterministic profile from entry through restore, with every implementation choice set to zero. | [Core numerics](https://webassembly.github.io/spec/core/exec/numerics.html#relaxed-operations) |
| Threads / shared memory / atomics | **Opt-in extension** | [Single-executor model](README.md#cooperative-core-threads), shared linear memory and the full atomic opcode set. Host-defined thread creation. | <https://github.com/WebAssembly/threads> |
| Stack switching | **Opt-in extension** | `ModuleFeatures(stackSwitching = true)` enables one-shot guest continuations, handlers, symmetric switch and exception injection. A suspension without a matching prompt escapes as `UnhandledWasmSuspension`. | [Proposal](https://github.com/WebAssembly/stack-switching/blob/f0b43efd4952e6520592e4d601f2c271ea6cd659/proposals/stack-switching/Explainer.md) |
| Custom descriptors | **Opt-in extension** | `ModuleFeatures(customDescriptors = true)` enables exact reference types and imports, described structs and identity-based casts. Descriptor slots are strong WasmGC edges. No JavaScript prototype operations. | [Proposal](https://github.com/WebAssembly/custom-descriptors/blob/99291ab1628bac3eace36e086744b5ec0c9ebedf/proposals/custom-descriptors/Overview.md) |
| Custom `name` section | **SHOULD** | Lazy, read-only module, function, local, label, type, table, memory, global, element, data, field and tag names. Malformed payloads are ignored. | [Core appendix](https://webassembly.github.io/spec/core/appendix/custom.html), [extended names](https://github.com/WebAssembly/extended-name-section/blob/main/proposals/extended-name-section/Overview.md) |
| Compact Import Section | **Opt-in extension** | `ModuleFeatures(compactImports = true)` expands both group encodings in declaration order. `maxImports` counts individual bindings. | [Proposal](https://github.com/WebAssembly/compact-import-section/blob/c968af8596355ad5ba4f78a1d2b291bd136ca249/proposals/compact-import-section/Overview.md) |
| Custom Page Sizes | **Opt-in extension** | `ModuleFeatures(customPageSizes = true)` accepts 1 and 65,536 bytes per page. Imports require equal page sizes. | [Proposal](https://github.com/WebAssembly/custom-page-sizes/blob/61c873a1860acad2772539164f284cc5110f1b1b/proposals/custom-page-sizes/Overview.md) |
| Relaxed Dead Code Validation | **Opt-in extension** | `relaxedDeadCodeValidation` changes stack operations after unconditional transfers in the current lexical frame. Structural and immediate checks still apply. | [Proposal](https://github.com/WebAssembly/relaxed-dead-code-validation/blob/829ad94dad4c98d94bc2bb6207739d11973ff373/proposals/relaxed-dead-code-validation/Overview.md) |
| Numeric WAT data | **Opt-in extension** | `WatComposer.compose(text, numericData = true)` writes little-endian scalar and SIMD values. Only text composition changes. | [Proposal](https://github.com/WebAssembly/wat-numeric-values/blob/6af2f33d2860390345e31580908cb4670730600e/proposals/wat-numeric-values/Overview.md) |
| Binary16 | **Experimental subset** | `halfPrecision` enables scalar memory conversions and 33 vector operations. [Rounding and omitted conversions](benchmarks/proposals/README.md#binary16). | [Proposal](https://github.com/WebAssembly/fp16/blob/c29bdf39fc848b4f6f3eeb42e4be8c027f7f0d8a/proposals/half-precision/Overview.md) |
| Rounding variants | **Opt-in extension** | `roundingVariants` selects direction per instruction. No host environment changes. | [Proposal](https://github.com/WebAssembly/rounding-mode-control/blob/b07cb1c1f2d45991b6c8429d814790abad899245/proposals/rounding-mode-control/Overview.md) |
| Multibyte array access | **Opt-in extension** | `multibyteArrayAccess` enables scalar and SIMD operations at byte offsets into numeric GC arrays. Stores require mutable elements. | [Proposal](https://github.com/WebAssembly/multibyte-array-access/blob/22b0619456da04c53a18620f6d0b4f6e202b0767/proposals/multibyte-array-access/Overview.md) |
| Acquire-release atomics | **Opt-in extension** | `threads` and `acquireReleaseAtomics` preserve explicit orders. The cooperative executor serializes all memory operations. | [Proposal](https://github.com/WebAssembly/acquire-release-atomics/blob/c232051c97a5fd463698fcfe82fb63ba6eed0eb0/proposals/acquire-release-atomics/Overview.md) |
| Compilation hints | **Ignored** | Custom sections are retained. Only the [offline generator study](benchmarks/proposals/README.md#compilation-priorities) decodes priorities. | [Proposal](https://github.com/WebAssembly/compilation-hints/blob/89e67030f433ac3faa38b7347721c2e333395ed0/proposals/compilation-hints/Overview.md) |
| Wide Arithmetic | **Opt-in extension** | Pass `features = ModuleFeatures(wideArithmetic = true)` to `Module.decode` or `ModuleValidator.validate`. Four operations at `0xfc 19–22` return low and high `i64` words in that order. | [Proposal](https://github.com/WebAssembly/wide-arithmetic/blob/main/proposals/wide-arithmetic/Overview.md) |
| Component Model / WIT | **Experimental** | [Component hosting](wasm-wasi-components/README.md) covers the Canonical ABI and versioned WASI interfaces. See §5.7 for independent Kotlin bindgen. | <https://github.com/WebAssembly/component-model> |

`[SPEC-1]` The Runtime MUST reject unsupported features at **validation** time with a diagnostic naming the feature, never by trapping mid-execution.

`[SPEC-2]` The Runtime MUST be able to instantiate and run unmodified output of the Kotlin/Wasm compiler (`wasm-js` module semantics minus JS interop imports, and `wasm-wasi` target), for the Kotlin versions pinned in the compatibility corpus (§8.3). Kotlin/Wasm docs: <https://kotlinlang.org/docs/wasm-overview.html>, <https://kotlinlang.org/docs/wasm-wasi.html>.

### 3.3 Non-goals (v1)

- Browser-engine delegation on JS targets (MAY come later as an internal backend, but feature parity — snapshots, fuel — requires the pure interpreter anyway).
- Parallel Wasm threads and Shared-Everything Threads.
- Being a general-purpose sandbox for hostile *host* code — the trust model is: host trusted, guest untrusted.

## 4. Architecture

### 4.1 Module boundaries

See the [module index](README.md#modules) for artifacts and responsibilities.
`:core` owns validation, common executable IR, runtime state and transitions.
It MUST be usable without WASI, snapshots, generated bindings or a compiler
backend. The snapshot codec controls the wire format. The runtime validates
the proposed execution and commits it with cooperating host participants.
Host adapters own external resource lifetimes and replay contracts.

`[ARCH-1]` `:core` MUST have exactly one third-party dependency: `kotlinx-coroutines-core` (<https://github.com/Kotlin/kotlinx.coroutines>). No reflection, no `java.*` beyond what KMP `jvmMain` needs internally.

`[ARCH-2]` The semantics, IR lowering, stack maps and state publication protocol MUST live in common Kotlin. Eligible bodies follow `ExecutableBody → SSA → RegisterPlan`. Platform-specific code MAY implement intrinsics or optional code generation. Each backend MUST preserve the observable behavior of the common interpreter and rejoin it at an [instruction boundary](wasm-core/EXECUTION.md#state-at-an-execution-boundary).

### 4.2 Supported Kotlin/platform targets

`[ARCH-3]` v1 targets: `jvm` (JDK 17+), `android` (API 26+), `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `linuxX64`, `linuxArm64`. `mingwX64` and `js`/`wasmJs` are SHOULD, post-1.0.

`[ARCH-4]` Use the Kotlin and coroutines versions in the [version catalog](gradle/libs.versions.toml).

### 4.3 Core object model

- `Module` owns the immutable validated program and its indices. Share it across stores.
- `Store` owns the execution stack, caches and resource accounting. One coroutine executes at a time. Use `StoreController` for concurrent control.
- `Instance` binds a module to local and imported state within one store.
- Start, exports and resume share an entry protocol for confinement, cancellation, roots and cleanup.

- `Value` and `Value.Ref` carry host-visible arguments, results and references. The operand and local stacks keep numeric values and `i31ref` unboxed.
- WasmGC arrays use typed storage. Structs share a layout per type. The [reference lifetime rules](README.md#wasmgc-memory-and-reference-lifetime) describe which references retain instances.

### 4.4 Runtime invariants

`[ARCH-5]` **Keep types available at runtime.** Each execution tier MUST be able to recover the Wasm types of live values at host calls, GC points and exits to the interpreter. Validated layouts and stack maps MAY supply this information for unboxed slots. Check reference subtyping, nullability and ownership at host boundaries.

`[ARCH-6]` **Keep host pointers private.** Guest-facing APIs MUST NOT expose host addresses. Validate guest offsets and lengths against the current linear memory before access. For host resources, use opaque references or handles and reject stale handles and access by the wrong owner.

`[ARCH-7]` **Keep stack storage private.** Host callbacks, heap objects and continuations MUST NOT retain pointers or borrowed views into live stack slots. Detach host arguments before calling out. Test stack growth, tail-call frame reuse and suspension with live references to ensure the values survive and retain their identity.

`[ARCH-8]` **Provide deep, low-overhead telemetry.** Hosts SHOULD be able to attribute work, calls, tier transitions, exits and compilation refusals to guest locations. Detailed collection MUST be optional and bounded. Measure its time and allocation cost on real guests on JVM and Native with collection off, sampled and fully enabled. Document sampling bias and any change of execution tier caused by instrumentation.

`[ARCH-9]` **Represent execution state as data.** At a supported suspension point, the runtime MUST be able to materialize guest frames, PCs, operands, live references, pending effects and fuel independently of the host call stack. Verify same-revision transfers between JVM and Native and between ARM64 and x64, including shared reference identity and effect order.

`[ARCH-10]` **Make compiled code disposable.** A resumable guest MUST be able to continue in the interpreter with the original module and compatible host bindings after all compiled code, caches and profiles are discarded. Compare cold restore against uninterrupted execution for results, traps, guest frames, effects and exact fuel.

## 5. Functional requirements

### 5.1 Decoding `[DEC]`

`[DEC-1]` The decoder MUST accept the full Wasm 3.0 binary grammar, including the grammars of opt-in extensions, so that unsupported constructs produce precise *validation* diagnostics rather than parse errors.

`[DEC-2]` Malformed-module handling MUST match the spec's `assert_malformed` corpus: every malformed input in the test suite is rejected at decode time with a position-carrying error. Decoding MUST be total — no exceptions other than the documented error type escape, no unbounded allocation driven by declared (unverified) sizes: section size fields are treated as claims, capped against actual input length.

`[DEC-3]` The `name` custom section SHOULD be decoded lazily and used in traps/stack traces.

### 5.2 Validation `[VAL]`

`[VAL-1]` Validation MUST implement the type system of the core spec (including GC subtyping and the `exnref` typing rules) and MUST be a separate, pure phase: a `Module` object existing implies validation succeeded.

`[VAL-2]` Enforce [structural ceilings](wasm-core/src/io/heapy/kwasm/binary/Validator.kt) independently of [store budgets](wasm-core/src/wasm/core/StoreConfig.kt). At 64 KiB per page the bounds are 2¹⁶ and 2⁴⁸ pages for i32 and i64. At one byte per page they are 2³² − 1 and 2⁶⁴ − 1. Tables admit 2³² − 1 and 2⁶⁴ − 1 elements respectively. A declaration exceeding a Core bound is invalid. A stricter local validation ceiling raises `LimitExceeded`. See [runtime allocation limits](README.md#store-limits-and-lifecycle).

`[VAL-3]` `assert_invalid` corpus green (see §8.1).

### 5.3 Execution core `[EXEC]`

`[EXEC-1]` The interpreter MUST keep the value stack and call frames as heap data structures in `Store`, never on the host thread stack. Host-stack depth per guest instruction MUST be O(1); guest recursion depth is bounded only by configured limits.

`[EXEC-2]` The top-level entry `suspend fun invoke(...)` and every host-import call site are suspension-capable. Calling a `suspend` host import MUST NOT block a thread while the host function is suspended.

`[EXEC-3]` `ExecutionLimits` bounds guest frames, operand slots and local slots independently. The [stack limits](README.md#store-limits-and-lifecycle) apply during execution and restoration. Constant evaluation MUST respect the operand limit. Exceeding the frame or local limit traps with `CALL_STACK_EXHAUSTED` and exceeding the operand limit traps with `STACK_EXHAUSTED`.

`[EXEC-4]` A `WasmTrap` carries a trap kind and synthetic guest frames. The top frame identifies the faulting source PC or the next unpaid PC for `OutOfFuel`. Older frames identify call sites. Module names are optional.

`[EXEC-5]` Exception handling: both legacy and `exnref` instruction sets MUST be executable, including cross-module tag identity. Host-thrown Kotlin exceptions crossing into the guest are NOT catchable by guest `catch_all` — they propagate to the host caller as-is. (Rationale: cancellation and host bugs must not be maskable by the guest; this matches the trap-vs-exception distinction of the EH spec.)

`[EXEC-6]` `CancellationException` MUST bypass guest handlers unconditionally and leave the `Store` in a defined "poisoned" state: further calls fail fast until the instance is discarded or restored from a snapshot.

`[EXEC-7]` Tail calls MUST reuse/replace the current heap frame (O(1) space per tail call).

`[EXEC-8]` The host GC reclaims guest objects. The runtime MUST store numeric arrays in primitive storage and keep `i31ref` unboxed on the operand stack. Guest weak references and finalization are outside the current scope.

`[EXEC-9]` `StoreConfig.canonicalizeNaNs` selects canonical NaNs for arithmetic operations that permit a choice. It defaults to `false`. The portable snapshot codec requires `true`. Vector arithmetic uses the lane type specified by the opcode. Scalar and vector constants, copies, selections, reinterpretations, sign operations, host transfers and snapshots preserve payload bits.

`[EXEC-10]` A finite `ExecutionLimits.maxGcHeapBytes` MUST bound the reachable guest arrays, structs, exceptions and continuations across the store using the [portable charge model](README.md#wasmgc-memory-and-reference-lifetime). Aliases and cycles count once. Allocation beyond this limit traps with `GC_HEAP_EXHAUSTED`. Embedders can inspect live and cumulative allocations while execution is idle or parked.

`[EXEC-11]` [Store storage limits](README.md#store-limits-and-lifecycle) apply to logical bytes of distinct memories and live table elements, including imports. A memory or table belongs to at most one store. Refused growth returns `-1` without modifying storage. Restore MUST validate projected usage before committing host state.

`[EXEC-12]` All execution tiers MUST obey the [common IR and state publication contract](wasm-core/EXECUTION.md). Optimizations MUST preserve source PCs, trap ordering, stack limits, fuel and checkpoint semantics. An optional compiler MAY specialize [guarded regions](wasm-core/EXECUTION.md#optional-vector-kernels). Execution and recovery MUST remain available without host code generation.

### 5.4 Suspension, cancellation, fuel `[SUSP]`

`[SUSP-1]` Cooperative checkpoints MUST be executed at least: on every function call, on every loop back-edge, and at least once per N straight-line instructions (N configurable, default 16,384), implemented as a single decrementing counter shared with fuel accounting. Checkpoint work when nothing is pending MUST be a counter decrement + branch.

`[SUSP-2]` At a checkpoint the Runtime MUST observe, in order: (a) cancellation of the calling coroutine's `Job` → throw `CancellationException` per `[EXEC-6]`; (b) fuel exhaustion → behavior per `[SUSP-3]`; (c) an explicit external pause request → suspend at a snapshot-capable point.

`[SUSP-3]` Each source instruction costs one unit of fuel by default. A host MAY supply a cost table. An unpaid instruction MUST have no effects. The store traps with `OutOfFuel` or parks until `addFuel` supplies the required balance. The controller MUST publish settled fuel before a pause, host import, fuel wait or invocation exit.

`[SUSP-4]` Fuel disabled (the default) MUST impose zero per-instruction cost beyond the `[SUSP-1]` checkpoint counter.

`[SUSP-5]` Overhead budget: checkpoints enabled vs. a build with checkpoints compiled out MUST cost ≤ 5% geomean on the benchmark suite (§8.6).

### 5.5 Snapshot & restore `[SNAP]`

`[SNAP-1]` A snapshot MAY be taken only when the instance is *suspended at a defined point*: (a) inside a `suspend` host import (captured as "pending import: function index + already-popped args"), (b) fuel-exhaustion suspension, (c) explicit pause `[SUSP-2c]`. Never mid-instruction; never from another thread while running.

`[SNAP-2]` Capture the instance storage, reachable guest heap, frames, value stack, pending import and optional host return protocol. A portable adapter supplies its return state during dispatch and exclusively owns resumption. Reject capture during adapter setup or cleanup. Host objects behind `externref` and open WASI resources require portable keys supplied through snapshot hooks.

`[SNAP-3]` The header contains magic, format version, runtime version, feature flags, and the SHA-256 of the exact module bytes. Restore MUST reject mismatched versions, module hash and execution limits. Format 6 records store-wide limits in bytes and table elements and requires identical alias groups for imported memories, tables, globals and tags. It uses little-endian sections, ordered 64 KiB blocks with a shortened raw tail for sparse memory, and numeric array payloads at the width specified by the verified module. A fresh restore installs captured state without rerunning guest initializers.

`[SNAP-4]` For one runtime revision, preserve observable execution across targets with `canonicalizeNaNs=true`, the deterministic Relaxed SIMD profile, matching limits and deterministic imports. The [transfer tests](wasm-tck/README.md#pinned-scheduled-conformance-gate) require identical bytes at corresponding stops and successful continuation on another architecture. Never serialize host addresses, compiled code or register scratch.

`[SNAP-5]` Integrity/confidentiality of snapshot bytes (signing, encryption) is the embedder's responsibility and out of scope; the format MUST however be safe to *decode* against hostile input (fuzzed, §8.4) — restore of malicious bytes may fail but must not corrupt the host.

`[SNAP-6]` Performance target (SHOULD): snapshot encode throughput ≥ 1 GiB/s of linear memory on desktop-class hardware; memory overhead ≤ 1× captured state (streaming encode).

`[SNAP-7]` Capture a stopped cooperative thread group or component as one graph. Preserve aliases across storage, suspended stacks and completed results. Each reachable guest object MUST count once against the graph budget. Resolve type indices in the allocating instance and tags by identity in the restored bindings. A detached continuation MUST preserve the executing instance of each saved function, even if a different graph member bound the arguments. Validate each frame in that module and check results across each call boundary. Reject heap and frame owners outside the graph.

### 5.6 WASI `[WASI]`

#### Preview 1

Spec: <https://github.com/WebAssembly/WASI/blob/wasi-0.1/preview1/docs.md>. Capability configuration follows the standard model: nothing is reachable unless preopened/granted.

`[WASI-1]` MUST implement: `args_get`, `args_sizes_get`, `environ_get`, `environ_sizes_get`, `clock_res_get`, `clock_time_get`, `fd_close`, `fd_fdstat_get`, `fd_prestat_get`, `fd_prestat_dir_name`, `fd_read`, `fd_seek`, `fd_write`, `path_open`, `proc_exit`, `random_get`, `sched_yield` — the set sufficient for Kotlin/Wasm `wasm-wasi`, Rust `wasm32-wasip1`, and TinyGo hello-world class programs.

`[WASI-2]` The Preview 1 linker MUST bind all 46 imports, including the remaining filesystem operations, clock and descriptor polling, and `sock_*`. Socket operations require explicitly granted descriptors. `proc_raise` applies guest process actions only. See [Preview 1](wasm-wasi/README.md) for unsupported actions and snapshot limits.

`[WASI-3]` Blocking-capable calls (`fd_read` on host streams, `poll_oneoff`) MUST be implemented as `suspend` host functions — WASI I/O parks coroutines, not threads.

`[WASI-4]` Filesystem backends: real FS (jvm/native) behind preopens, plus an in-memory FS in `commonMain` for tests and iOS-friendly embedding.

`[WASI-5]` A snapshot MUST preserve the descriptor table, a pending close and completed vectors of a suspended read or write. Restore MUST validate the pending vector operation against the target binding and memory before committing host state. Resource hooks own replay of the in-flight host operation. See [WASI snapshots](wasm-wasi/README.md).

#### Components

`[WASI-6]` A component host MUST check the full interface name and member types before running guest initializers. A patch fallback requires a declared rule within one minor line. Mixed 0.2 and 0.3 imports MUST remain independent. Ambiguous command or HTTP exports require an explicit choice.

`[WASI-7]` Preserve the direct Preview 1 path independently of the [component host](wasm-wasi-components/README.md). Check the [pinned manifests](wasm-tck/components/README.md), worlds and executed exports separately on each TCK target. A component snapshot MUST preserve the complete recoverable graph or reject capture.

`[WASI-8]` Cooperative guest threads share one Store executor and fuel budget. The host MUST authorize socket and HTTP operations explicitly. Linking an interface alone grants no network access.

`[WASI-9]` [HTTP service capture](wasm-wasi-components/README.md#transfer-between-requests) MUST reject pending exchanges and unfinished callbacks. Finishing an async guest after it returns its result is an explicit, metered operation. Restore MUST match the handler and the authorized service policy, preserve owned request state and perform no guest call or external write.

### 5.7 Toolchain: shared-interface bindgen `[BIND]`

`[BIND-1]` A Kotlin interface annotated `@WasmBoundary` in `commonMain`, restricted to a documented type subset (Int/Long/Float/Double/Boolean/String/ByteArray, `@Serializable` data classes, sealed hierarchies of those; `suspend` allowed), is the IDL.

`[BIND-2]` KSP (<https://kotlinlang.org/docs/ksp-overview.html>, <https://github.com/google/ksp>) generates: (a) **host side** — a typed facade over `Instance` (exports) and import registration from a host implementation of the interface; (b) **guest side** — `@WasmExport`/import glue for the Kotlin/Wasm target. Serialization of composite types crosses the boundary via `kotlinx.serialization` (<https://github.com/Kotlin/kotlinx.serialization>) with a fixed binary codec; layout is an internal ABI, versioned.

`[BIND-3]` `suspend` in the interface maps to a suspend host import (host side) and to a blocking-style call in the guest (until guest-side async exists in the toolchain).

`[BIND-4]` The Gradle plugin wires: compiling the guest KMP module to `.wasm`, running bindgen, embedding the binary as a resource, and (dev mode) file-watch reload.

`[BIND-5]` WIT/Component Model bindgen (WIT: <https://github.com/WebAssembly/component-model/blob/main/design/mvp/WIT.md>, Canonical ABI: <https://github.com/WebAssembly/component-model/blob/main/design/mvp/CanonicalABI.md>) is a stretch milestone (M7): mapping WIT `variant`→sealed class, `record`→data class, `resource`→`AutoCloseable` handle, future async→`suspend`. The bindgen layer MUST be runtime-agnostic in its core so it can also emit Chicory-targeting host glue on JVM.

## 6. Non-functional requirements `[NFR]`

`[NFR-1]` **Performance**: geomean wall-time on the §8.6 suite ≤ 2.5× of the Chasm interpreter on JVM and Native (measured per-target). Startup: decode+validate+instantiate of a 5 MB module ≤ 150 ms on JVM warm, ≤ 400 ms on iOS-class hardware.

`[NFR-2]` **Footprint**: `:core` adds ≤ 1.5 MB to an iOS release binary; zero reflection so GraalVM native-image and R8 full mode work without configs.

`[NFR-3]` **API stability**: pre-1.0 everything `@ExperimentalKwasmApi`; post-1.0 semver with explicit-API mode on.

`[NFR-4]` **Error taxonomy**: sealed hierarchies for decode/validate/instantiate/trap/limit/snapshot errors; every error message states *what*, *where* (byte offset or function), and *which limit/feature* if applicable.

`[NFR-5]` **Observability**: an optional `ExecutionListener` (per-call, per-checkpoint granularity — not per-instruction in release builds) for metering, tracing, and debuggers.

## 7. Security requirements `[SEC]`

`[SEC-1]` All guest-reachable state in the portable runtime MUST use bounds-checked Kotlin data. It MUST NOT use `sun.misc.Unsafe` or off-heap guest memory. Experimental code generators are isolated in the optional benchmark project. A Runtime bug must degrade to a Kotlin exception, never host memory corruption (the "double sandbox" property).

`[SEC-2]` No ambient authority: zero imports ⇒ pure compute. WASI grants are explicit, path-confined (preopen escape via `..`/symlinks MUST be blocked and tested).

`[SEC-3]` Decoder/validator/snapshot-decoder MUST hold up under continuous fuzzing (§8.4) with sanitized allocation limits — hostile inputs may fail, never hang unbounded or allocate unbounded.

`[SEC-4]` Resource ceilings from `[VAL-2]`/`[EXEC-3]` plus wall-clock control via cancellation `[SUSP-2]` are the documented DoS answer; the docs MUST state plainly that hard CPU isolation still requires process isolation.

## 8. Conformance and TCK

### 8.1 Core specification test suite (primary TCK)

`[TCK-1]` Convert the complete pinned corpus using WABT and wasm-tools. Execute all commands, including registrations, definitions, instantiations and negative assertions. Keep decoder, validation, linking, initialization, exception, trap and exhaustion outcomes distinct.

`[TCK-2]` Require every script and command in the [pinned manifest](wasm-tck/README.md#pinned-scheduled-conformance-gate) on JVM, Linux x64 and arm64, macOS arm64 and the arm64 iOS simulator. Reject missing reports and exclusions. Track converter limitations separately and run the affected scripts with the alternate converter.

`[TCK-3]` Run each script in the default VM, with unit costs forcing individual source instructions and with deterministic arithmetic NaNs. Check reached opcode sets on each target. On JVM also replay after composing text modules and compare fixed-width SIMD with Wasmtime.

### 8.2 WASI TCK

`[TCK-4]` Require the [pinned WASI Preview 1 fixtures](wasm-tck/README.md#official-wasi-preview-1-testsuite) on the same five targets, counted separately from Core.

### 8.3 Kotlin/Wasm compatibility corpus

`[TCK-5]` Build the [Kotlin/Wasm compatibility corpus](wasm-bindgen-runtime/KOTLIN_WASM_COMPATIBILITY.md) from source with the two pinned compilers and both exception encodings. Each row MUST run the guest tests and generated bindings on JVM and Native.

### 8.4 Differential and fuzz testing

`[TCK-6]` Differential execution: modules generated by `wasm-smith` (<https://github.com/bytecodealliance/wasm-tools/tree/main/crates/wasm-smith>, CLI `wasm-tools smith`) run against the reference interpreter and/or wasmtime, and additionally against the wasm3 interpreter (<https://github.com/wasm3/wasm3>) built from source under two pinned refs (stable tag + a frozen `main` commit) for triangulation; any divergence in result/trap kind is a bug. wasm3 abstains from f32/f64 invocations because its CLI prints floats via lossy `%.7g`/`%.15g` formatting, so abstained engines never cause a divergence on their own. Nightly, with corpus minimization.

`[TCK-7]` Decoder/validator fuzzing on raw bytes; snapshot fuzzing both ways: (a) hostile snapshot bytes into `restore` `[SNAP-5]`; (b) property test — run k steps, snapshot, restore (same and cross-target), run to completion ⇒ state/result identical to an uninterrupted run `[SNAP-4]`.

### 8.5 Suspension-semantics tests (unique to this Runtime)

`[TCK-8]` Dedicated suite: cancellation at every checkpoint class; `withTimeout` around deep recursion and tight loops; suspend imports resuming on different dispatcher threads; fuel `Suspend` policy refuel/resume; poisoned-store behavior `[EXEC-6]`; guest inability to catch host exceptions `[EXEC-5]`.

### 8.6 Performance suite

`[TCK-9]` Benchmarks under `kotlinx-benchmark` + a native-image job: `fib(35)`, CoreMark-wasm, SHA-256 loop, JSON parse inside guest, call-boundary microbench (host↔guest roundtrip, suspend and plain), snapshot encode/restore of 64 MiB. Baselines recorded for Chasm (JVM & Native) and Chicory interpreter/compiler (JVM) for context; regressions gate on self-history, comparisons are informational. Sightglass methodology reference: <https://github.com/bytecodealliance/sightglass>.

## 9. Milestones and acceptance criteria

| M | Deliverable | Gate |
|---|---|---|
| **M0** | Decoder + validator + wast harness | `assert_malformed`/`assert_invalid` green (non-excluded); limits `[VAL-2]` |
| **M1** | Core 3.0 interpreter, including SIMD | §8.1 on five targets and `[EXEC-1..4]` |
| **M2** | Suspension: suspend imports, cancellation, fuel | `[SUSP-*]`, §8.5 suite; overhead ≤ 5% `[SUSP-5]` |
| **M3** | GC + typed refs + EH×2 + tail calls | Core tests and compiler matrix `[SPEC-2]` |
| **M4** | Snapshot/restore + determinism | `[SNAP-*]`; cross-target round-trip in CI; fuzz `[TCK-7]` |
| **M5** | WASI Preview 1 subset | wasi-testsuite subset green `[TCK-4]` |
| **M6** | KSP bindgen + Gradle plugin | generated bindings in `[TCK-5]` and sample app (server JVM ↔ iOS demo) |
| **M7** *(stretch)* | WIT bindgen prototype; Chicory-targeting host glue; `wasmJs` delegation backend | WIT sample world round-trips; bindgen runs on two runtimes |

Flagship demo (post-M6): a durable Kotlin plugin — starts on a JVM server, is snapshotted mid-`suspend`, restored on an iOS device, finishes there.

## 10. Open questions

1. Which measured hot regions warrant extending the [register VM](wasm-core/EXECUTION.md#ssa-and-register-execution) or generating host code?
2. Long-term EH story: drop legacy encoding once the Kotlin toolchain defaults to `exnref`?
3. GC deep-mapping onto host classes (zero-copy strings, direct `externref` field access) — research track, JVM-first?
4. Which workloads warrant a general parallel memory backend beyond the [fixed-memory experiment](benchmarks/threads/README.md)?

## 11. References

**Specifications & proposals**
- [Core 3.0 baseline](#31-specification-baseline)
- Wasm 3.0: <https://webassembly.org/news/2025-09-17-wasm-3.0/> · Wasm 2.0: <https://webassembly.org/news/2025-03-20-wasm-2.0/> · Features matrix: <https://webassembly.org/features/>
- GC: <https://github.com/WebAssembly/gc> · Function refs: <https://github.com/WebAssembly/function-references> · EH: <https://github.com/WebAssembly/exception-handling> · Tail call: <https://github.com/WebAssembly/tail-call> · Extended const: <https://github.com/WebAssembly/extended-const> · Multi-memory: <https://github.com/WebAssembly/multi-memory> · Memory64 (archived): <https://github.com/WebAssembly/memory64> · Threads: <https://github.com/WebAssembly/threads> · Relaxed SIMD: <https://github.com/WebAssembly/relaxed-simd> · Branch hinting: <https://github.com/WebAssembly/branch-hinting> · Stack switching: <https://github.com/WebAssembly/stack-switching>
- WASI: <https://github.com/WebAssembly/WASI> · Preview 1: <https://github.com/WebAssembly/WASI/blob/wasi-0.1/preview1/docs.md> · Component Model: <https://github.com/WebAssembly/component-model> (WIT, Canonical ABI under `design/mvp/`)

**Test infrastructure**
- Spec tests: <https://github.com/WebAssembly/spec/tree/main/test/core> · Aggregated: <https://github.com/WebAssembly/testsuite> · Reference interpreter: <https://github.com/WebAssembly/spec/tree/main/interpreter>
- WABT / wast2json: <https://github.com/WebAssembly/wabt> · wasi-testsuite: <https://github.com/WebAssembly/wasi-testsuite> · wasm-tools & wasm-smith: <https://github.com/bytecodealliance/wasm-tools> · Binaryen (guest tooling): <https://github.com/WebAssembly/binaryen> · Sightglass: <https://github.com/bytecodealliance/sightglass>

**Kotlin ecosystem**
- Kotlin/Wasm: <https://kotlinlang.org/docs/wasm-overview.html> · Kotlin/Wasm+WASI: <https://kotlinlang.org/docs/wasm-wasi.html> · KSP: <https://kotlinlang.org/docs/ksp-overview.html>, <https://github.com/google/ksp>
- kotlinx.coroutines: <https://github.com/Kotlin/kotlinx.coroutines> · kotlinx.serialization: <https://github.com/Kotlin/kotlinx.serialization> · kotlinx-io: <https://github.com/Kotlin/kotlinx-io>

**Prior art (context for design decisions)**
- Chasm (KMP interpreter): <https://github.com/CharlieTap/chasm> · Chicory (JVM, interpreter + bytecode compiler): <https://github.com/dylibso/chicory>, <https://chicory.dev> · wazero (pure Go): <https://wazero.dev> · wasm3 (fast C interpreter): <https://github.com/wasm3/wasm3>
- wasmtime fuel & epoch interruption: <https://docs.wasmtime.dev/examples-interrupting-wasm.html>
- Durable execution over Wasm: Golem — <https://github.com/golemcloud/golem> · Plugin systems over Wasm: Extism — <https://extism.org>

**Process**
- RFC 2119: <https://www.rfc-editor.org/rfc/rfc2119> · RFC 8174: <https://www.rfc-editor.org/rfc/rfc8174>
