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
abandoning a response, then `service.close()` and `store.cancel()` at shutdown.

`WasiHttp(client = …, next = …)` accepts host transports or other services.
The host supplies the transport, enforces its timeouts and chooses its own
network permissions. Both callbacks default to absent. The
[middleware test](src/commonTest/kotlin/io/heapy/kwasm/wasi/components/HttpTest.kt)
exercises both paths using in-process handlers.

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
in all six packages and 0.3.3 in all except sockets. The socket world links at
0.3.3 and [host tests](src/commonTest/kotlin/io/heapy/kwasm/wasi/components/SocketsTest.kt)
exercise it directly, including IPv4, IPv6, cancellation and timeouts.

The [0.2 guests](../wasm-tck/components/p2.json) and mixed-version fixtures
use a **subset** of the 0.2.12 provider. It installs 102 of 177 function
contracts including the command export. The versions below describe the
[observed binary contracts](../wasm-tck/components/guests.wit.txt).

| WASI 0.2 package | Functions | Guest versions | Scope |
| --- | ---: | --- | --- |
| `wasi:cli` | 12 | 0.2.0, 0.2.4, 0.2.9, 0.2.12 | `command`, including the Kotlin adapter and an independent 0.2.12 command. The 0.2.0 exports of mixed guests are tracked separately. |
| `wasi:io` | 19 | 0.2.4, 0.2.9, 0.2.12 | `imports` with streams, errors and polling |
| `wasi:clocks` | 6 | 0.2.9, 0.2.12 | `imports` with wall and monotonic clocks |
| `wasi:random` | 5 | 0.2.9, 0.2.12 | `imports` with exact-length random bytes, words and seed |
| `wasi:filesystem` | 7 | 0.2.12 | Subset of `imports` with preopens, descriptor type and stat, read/write/append via streams and filesystem error codes. |
| `wasi:http` | 53 | 0.2.9 | Kotlin `proxy` with incoming and outgoing handlers, headers, bodies and trailers |
| `wasi:sockets` | 0 | — | No 0.2 socket provider |

The 0.3.0 corpus uses 0.2.4 imports. A separate set of guests exercises 0.3.3
without 0.2. See [reproduction commands](../wasm-tck/components/README.md) and
[measurement protocol](../benchmarks/wasi-study/README.md). Run
`./gradlew :component:jvmTest :wasi-components:jvmTest` for local ABI,
resource, scheduler and package checks.

## Runtime boundaries

The [Component Model feature set](https://github.com/WebAssembly/WASI/blob/v0.3.3/docs/ComponentModelFeatures.md)
includes async calls, streams, futures, maps, name attributes and cooperative
threads. Cooperating guest threads share fuel and a single Store executor.
Canonical transfers use 32-bit memory. Parallel guest threads, shared memory,
stackful async lift, synchronous channel copying, asynchronous cancellation
built-ins, component-level start, timezone and HTTP filter extensions are
outside this profile. `ComponentLimits` bounds the size of the graph, handle
tables, runnable tasks, host operations and data transfers.

For portable state use `StoreConfig(canonicalizeNaNs = true)` and
`WasiComponents.linker()`. Capture from outside the invocation with
`instance.captureSnapshot()`. Restore with a fresh host's
`linker.restore(component, bytes, config, hooks)` and call `resume()` if the
capture was taken during a wait. A restored instance owns a fresh Store.
Use the same runtime revision, component, dependencies, bindings and compatible
capabilities. Restore skips Core starts.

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
