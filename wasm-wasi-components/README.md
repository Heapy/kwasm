# Hosting WASI components

Use `:wasi-components` for WebAssembly components. It depends on `:component`
and `:wasi`. A Core binary with `wasi_snapshot_preview1` imports still runs
directly through [Preview 1](../wasm-wasi/README.md). `WasmFormat.detect(bytes)`
identifies the binary layer before decoding. Neither path invokes an external
runtime or parses WIT at execution time.

## Run a command

[Stage the guests](../wasm-tck/components/README.md). Pass the bytes of
`build/wasi-components/suite/sum-p2.wasm` to this Kotlin host.

```kotlin
import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.components.WasiComponents

@OptIn(ExperimentalKwasmApi::class)
suspend fun sum(bytes: ByteArray): String {
    val output = BufferWasiOutput.bounded(maxBytes = 1024)
    val host = WasiComponents(WasiConfig(
        arguments = listOf("sum.wasm", "10", "-3", "35"),
        standardOutput = output,
    ))
    val store = Store()
    try {
        check(host.run(Component.decode(bytes), "wasi:cli/run@0.2.12", store) == 0)
        return output.text()
    } finally {
        store.cancel()
    }
}
```

Decode once. Use a fresh configuration and linker for each independent instance. `run`
selects a single enabled command or requires the exact export name. A trap,
link error or explicit error result never retries a different entry. For a
named interface with `implements`, pass its declared name. `external-id`
is metadata available from `importName` and `exportName`.

Version matching is per interface. An exact binding takes precedence over an
explicit `ComponentLinker.allowPatch(requested, provided)` rule. The WASI
provider maps earlier patches to 0.2.12 or 0.3.3 in the same minor line only
after checking the required member signatures. Turning off `preview3` keeps
standalone 0.2 guests runnable. A component that requires both sets of imports
still needs both providers, even when calling its older entry.

## Serve HTTP

Use `WasiComponents.httpService(component, entry, store)` for
`wasi:http/handler@0.3.0`, `wasi:http/handler@0.3.3` or the Kotlin proxy's
`wasi:http/incoming-handler@0.2.9`. Call `service.handle(WasiHttpRequest(...))`.
A service owns one instance. Complete each response before the next request.
`body.transferTo(output)` streams the response and returns trailers.
`body.readAll(maxBytes)` buffers a bounded response. Call `body.close()` if
abandoning a response. At shutdown call `service.close()`. Cancel a Store
you supplied separately. A restored service and one created without an
explicit Store own their Store and cancel it on close.

`WasiHttp(client = …, next = …)` accepts host transports or other services.
The host supplies the transport, enforces its timeouts and chooses its own
network permissions. Both callbacks default to absent. The
[middleware test](src/commonTest/kotlin/io/heapy/kwasm/wasi/components/HttpTest.kt)
exercises both paths using in-process handlers.

### Transfer between requests

Use the [portable configuration](#runtime-boundaries) on both hosts.
A separate step finishes callbacks that returned a result before completing
their work. It executes guest instructions and can wait for host operations,
so apply the same fuel and cancellation policy as for a request.

```kotlin
val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 100_000_000L)
val store = Store(config)
val service = source.httpService(component, store = store)
val image = try {
    val reply = service.handle(request)
    try { reply.body.transferTo(output) } finally { reply.body.close() }
    service.awaitIdle()
    service.captureSnapshot()
} finally {
    try { service.close() } finally { store.cancel() }
}
val copy = destination.restoreHttpService(component, image, config = config)
try {
    // Serve the next request here. Restore did not invoke the handler.
} finally {
    copy.close()
}
```

Pass the same explicit `entry` on both hosts for an ambiguous export.
Wait for every outstanding response to finish closing, including its
release callback. Capture leaves the source usable, spends no fuel and
rejects outstanding work. A service snapshot requires the same handler,
WASI capabilities and external `servicePolicy`. Guest-owned Preview 2
request handles can outlive a response. After transfer or closure of the body
the host can preserve the method, target, ordered header values and consumption
state. It releases its reference to the body on transfer. Retaining request
handles still consumes handle slots and space in the image. Live bodies or
dependent header views prevent capture. Other external handles require
corresponding `ComponentResourceHooks`.

## Version and world coverage

See the [host matrix](../README.md#supported-targets) and
[verification results](../wasm-tck/components/RESULTS.md). The
[WIT inventory](../wasm-tck/components/stable.wit.txt) and
[installed signatures test](src/jvmTest/kotlin/io/heapy/kwasm/wasi/components/StableWitTest.kt)
cover all **25 interfaces, 66 types and 127 functions** of the stable 0.3.3
packages, including the guest command entry. The TCK links all eight worlds
with both synchronous and callback adapters. The [guest manifest](../wasm-tck/components/p3.json)
records which entries run. Signature and link coverage alone cannot establish
behavioral conformance for every operation.

| WASI 0.3.3 package | Functions | Worlds | Exercised behavior and host limits |
| --- | ---: | --- | --- |
| `wasi:cli` | 12 | `imports`, `command` | Async `run`, arguments, environment, cwd, exit status, terminals and byte streams. No inherited streams or environment. |
| `wasi:clocks` | 6 | `imports` | System and monotonic clocks, relative and absolute waits. Supply `sleep` to control scheduling. |
| `wasi:random` | 5 | `imports` | Separate secure and insecure sources. Byte lists may be short and are capped at 64 KiB and the host transfer limit. |
| `wasi:filesystem` | 26 | `imports` | Explicit preopens and rights, metadata, directories, links and streaming I/O. [Backend limits](../wasm-wasi/README.md) apply, including Native symlink handling. |
| `wasi:sockets` | 41 | `imports` | DNS, TCP and UDP require `WasiNetwork`. The default grant confines addresses to loopback and resolves `localhost`. Other DNS names need an explicit resolver. Socket options depend on the platform. |
| `wasi:http` | 37 | `service`, `middleware` | Streaming messages, trailers, client and next-handler capabilities. The embedding application supplies HTTP dispatch. |

The [guest signatures](../wasm-tck/components/guests.wit.txt) include 0.3.0
in all six packages and 0.3.3 in all six. The [socket guests](src/commonTest/kotlin/io/heapy/kwasm/wasi/components/SocketGuestTest.kt)
resolve localhost and use a loopback UDP socket on both minor versions.
The 0.2 command connects two TCP peers, shuts down the send half and
checks the return path after EOF. The 0.3 suite now exercises all 127
stable functions through the guest ABI. The [body consumer](../wasm-tck/components/worlds/consume-p3.wat)
moves a response, reads its bytes and closes the stream and both futures.
[Host tests](src/commonTest/kotlin/io/heapy/kwasm/wasi/components/SocketsTest.kt)
also exercise TCP, IPv4, IPv6, cancellation and timeouts.

The 0.2.12 provider covers **31 interfaces, 116 types and 177 functions**
including the command export. The [0.2 guests](../wasm-tck/components/p2.json)
invoke every stable function through the component ABI. The versions below describe the
[observed binary contracts](../wasm-tck/components/guests.wit.txt).

| WASI 0.2 package | Functions | Guest versions | Scope |
| --- | ---: | --- | --- |
| `wasi:cli` | 12 | 0.2.0, 0.2.4, 0.2.9, 0.2.12 | `command`, including the Kotlin adapter and an independent 0.2.12 command. The 0.2.0 exports of mixed guests are tracked separately. |
| `wasi:io` | 19 | 0.2.4, 0.2.9, 0.2.12 | `imports` with streams, errors and polling |
| `wasi:clocks` | 6 | 0.2.9, 0.2.12 | `imports` with wall and monotonic clocks |
| `wasi:random` | 5 | 0.2.9, 0.2.12 | `imports` with exact-length random bytes, words and seed |
| `wasi:filesystem` | 30 | 0.2.12 | Preopens, rights, metadata, directories, links, direct and streaming I/O. [Backend limits](../wasm-wasi/README.md) apply. |
| `wasi:http` | 53 | 0.2.9, 0.2.12 | Kotlin `proxy`, outgoing requests, timeouts, headers, bodies and trailers |
| `wasi:sockets` | 52 | 0.2.12 | `WasiNetwork` governs resolution, TCP and UDP. Start and finish methods cooperate with `wasi:io/poll`. |

Use [call evidence](../wasm-tck/components/README.md#which-members-ran)
to distinguish guest imports from direct host tests.
Socket and address-resolution operations require an explicit
[grant](src/commonMain/kotlin/io/heapy/kwasm/wasi/components/WasiNetwork.kt).
The two versions share the host socket quota. The listener remains
active across idle intervals. Cancel or drop its stream to stop accepting.
Keepalive durations are rounded to whole seconds. Native configures
TCP options and unicast hop limits. JVM applies the keepalive settings
available on the channel. The JVM unicast hop limit is stored for the guest
because NIO only exposes multicast TTL. The backlog cannot be changed
after the JVM listener has bound. Polling of OS readiness uses 1 ms checks.

The 0.3.0 corpus uses 0.2.4 imports. A separate set of guests exercises 0.3.3
without 0.2. See [reproduction commands](../wasm-tck/components/README.md) and
[measurement protocol](../benchmarks/wasi-study/README.md). Run
`./gradlew :component:jvmTest :wasi-components:jvmTest` for local ABI,
resource, scheduler and package checks.

## Runtime boundaries

The [Component Model feature set](https://github.com/WebAssembly/WASI/blob/v0.3.3/docs/ComponentModelFeatures.md)
includes async calls, streams, futures, maps, name attributes and cooperative
threads. Cooperating guest threads share fuel and a single Store executor.
Each adapter follows its selected memory's address type. With memory64,
pointers, lengths, indirect results and all four realloc arguments use i64.
The high bit tags compact UTF-16. Transfer limits still apply before
narrowing host counts. Thread table indices follow the table type
independently of the closure and context widths. See the [wide
fixtures](../wasm-tck/components/abi/strings64.wat).
A stackful async lift returns through `task.return` and can park its Core
stack in a synchronous stream or future copy. Other stackful entries do
not contend for the instance's shadow stack. A cancellation request can
be delivered at queued entry or to a callback. It does not synthesize a
waitable event for a parked stackful call. Asynchronous cancellation of
copies and subtasks can return `BLOCKED`. Retain the buffer until the
completion event. `ComponentLimits` bounds live handles across the graph,
running and queued guest threads, host operations and data transfers.
External cancellation joins host tasks before releasing owned resources.
Shared-Everything functions and concurrent execution of guest stacks,
timezone and HTTP filter extensions are outside this profile.

Register pure input values with `defineValue`. Core and component starts
run in declaration order after link validation. Read a linear export once
with `takeValue`. Close the instance to release unclaimed exports. An
unclaimed guest stream or future can travel with its peer. An external
channel without a portable codec prevents capture. The [pinned binary
draft](https://github.com/WebAssembly/component-model/blob/79e3205ce5226dbe7dcd0ab9e6279624b9785c8c/design/mvp/Binary.md)
also permits literal values and multiple starts. Their binary fixtures
are tested separately from the features accepted by wasm-tools 1.264.

For portable state use `StoreConfig(canonicalizeNaNs = true)` and
`WasiComponents.linker()`. Capture from outside the invocation with
`instance.captureSnapshot()`. Restore with a fresh host's
`linker.restore(component, bytes, config, hooks)` and call `resume()` if the
capture was taken during a wait. A restored instance owns a fresh Store.
Use the same runtime revision, component, dependencies, bindings and compatible
capabilities. Restore skips both Core and component starts.

[Transfer tests](../wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/ComponentTransfer.kt)
preserve a timer's remaining duration and resume a short write after its
acknowledged prefix. External streams and preopens require
`WasiSnapshotResourceHooks`. Network or HTTP policies require an explicit
`servicePolicy` identity for the resolver, address checks and transports.
The target must also match the loopback setting, socket count and timeout.
Live file descriptors, outstanding borrows, opaque
host continuations, unsupported channel states and active stacks spanning
Core modules reject capture. Store snapshots with the same confidentiality
and integrity protections as the guest's data.
