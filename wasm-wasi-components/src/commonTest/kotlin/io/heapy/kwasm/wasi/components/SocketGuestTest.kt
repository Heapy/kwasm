package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.Store
import io.heapy.kwasm.component.*
import kotlinx.coroutines.*
import kotlin.test.*

class SocketGuestTest {
    private suspend fun run(
        minor: Int,
        network: WasiNetwork?,
        operation: suspend (Store, Host, suspend () -> Any?) -> Unit,
    ) {
        val services = WasiComponents(preview2 = minor == 2, preview3 = minor == 3, network = network)
        val host = Host(services)
        val linker = ComponentLinker()
        services.bindings(host).install(linker)
        val component = Component.decode(socketFixture(minor))
        val store = Store()
        val instance = linker.instantiate(component, store)
        try {
            operation(store, host) { instance.call(component.exports.single(), "run") }
            assertEquals(0, host.sockets.count, "guest socket not closed before disposal for 0.$minor")
        } finally {
            try { instance.close() } finally { store.cancel() }
        }
        assertEquals(0, host.sockets.count)
    }

    @Test
    fun loopbackRequiresAGrantAndLookupHonorsTheDeadline(): Unit = runBlocking {
        withTimeout(15_000L) {
            for (minor in listOf(2, 3)) {
                run(minor, null) { _, _, call -> assertEquals(err(), call()) }
                val permits = if (minor == 2) 3 else 1
                for (n in 1 until permits) {
                    run(minor, WasiNetwork(maxSockets = n)) { _, _, call -> assertEquals(err(), call()) }
                }
                run(minor, WasiNetwork(maxSockets = permits)) { _, _, call -> assertEquals(ok(), call()) }
                var expired = false
                val timeout = WasiNetwork(timeoutMillis = 10, lookup = {
                    try { awaitCancellation() } finally { expired = true }
                })
                run(minor, timeout) { _, _, call ->
                    assertEquals(err(), call())
                    assertTrue(expired)
                }
            }
        }
    }

    @Test
    fun cancellationClosesTheBoundSocketAndJoinsTheResolver(): Unit = runBlocking {
        withTimeout(15_000L) {
            for (minor in listOf(2, 3)) {
                val started = CompletableDeferred<String>()
                val stopped = CompletableDeferred<Unit>()
                val network = WasiNetwork(lookup = { name ->
                    started.complete(name)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                })
                run(minor, network) { store, host, call ->
                    val running = async { call() }
                    assertEquals("localhost", started.await())
                    assertEquals(1, host.sockets.count)
                    store.cancel()
                    assertFailsWith<CancellationException> { running.await() }
                    assertTrue(stopped.isCompleted)
                }
            }
        }
    }
}
