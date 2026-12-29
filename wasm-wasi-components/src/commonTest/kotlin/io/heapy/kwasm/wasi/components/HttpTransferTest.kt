package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.component.ComponentTrap
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.component.ComponentLinkException
import io.heapy.kwasm.component.restore
import io.heapy.kwasm.wasi.ByteArrayWasiInput
import kotlin.test.*
import kotlinx.coroutines.*

class HttpTransferTest {
    private val component = Component.decode(middlewareFixture())
    private val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 10_000)

    @Test
    fun retainedRequestStoresOnlyTheHeadAndConsumptionState(): Unit = runBlocking {
        var releases = 0
        val type = "wasi:http/types@0.2.9#incoming-request"
        val http = WasiHttp()
        val hooks = http.snapshotHooks(null, SnapshotLimits())
        val request = Incoming(http.incoming(WasiHttpRequest(
            "PATCH", "/a?b", "https", "example.org",
            listOf("X-N" to byteArrayOf(65), "x-n" to byteArrayOf(66, -1)),
            WasiHttpBody(release = { releases++ }),
        )))
        assertFailsWith<SnapshotStateException> { hooks.externalize(type, request) }
        val body = request.consume().unwrapHttp() as IncomingBody
        body.drop()
        assertEquals(1, releases)
        val view = request.message.headers.copy(true, request.child())
        assertFailsWith<SnapshotStateException> { hooks.externalize(type, request) }
        view.drop()
        val key = assertNotNull(hooks.externalize(type, request))
        val copy = hooks.rehydrate(type, key) as Incoming
        assertEquals("PATCH", copy.message.head.method)
        assertEquals("/a?b", copy.message.head.path)
        assertEquals("https", copy.message.head.scheme)
        assertEquals("example.org", copy.message.head.authority)
        val values = copy.message.headers.get("x-n")
        assertContentEquals(byteArrayOf(65), values.first())
        assertContentEquals(byteArrayOf(66, -1), values.last())
        assertEquals("err", copy.consume().case)
        assertContentEquals(key, hooks.externalize(type, copy))
        assertFailsWith<SnapshotFormatException> { hooks.rehydrate(type, key + 1.toByte()) }
        assertFailsWith<SnapshotFormatException> { hooks.rehydrate(type, key.copyOf(key.size - 1)) }
        assertFailsWith<SnapshotFormatException> { http.snapshotHooks(null, SnapshotLimits(maxExternKeyBytes = 1)).rehydrate(type, key) }
        assertFailsWith<SnapshotStateException> { http.snapshotHooks(null, SnapshotLimits(maxExternKeyBytes = 1)).externalize(type, copy) }
        assertNull(hooks.rehydrate(type + "-other", key))
        assertNull(hooks.rehydrate("wasi:http/types@0.3.0#incoming-request", key))
        assertFailsWith<SnapshotFormatException> {
            WasiHttp(forbiddenHeaders = setOf("X-N")).snapshotHooks(null, SnapshotLimits()).rehydrate(type, key)
        }
        request.drop()
        copy.drop()
        assertEquals(1, releases)

        val closed = Incoming(http.incoming(WasiHttpRequest(pathWithQuery = null, scheme = null, authority = null)))
        closed.message.drop()
        val restored = hooks.rehydrate(type, assertNotNull(hooks.externalize(type, closed))) as Incoming
        assertNull(restored.message.head.scheme)
        assertFailsWith<ComponentTrap> { restored.consume() }
        assertFailsWith<ComponentTrap> { closed.consume() }
        assertContentEquals(hooks.externalize(type, closed), hooks.externalize(type, restored))
        closed.drop()
        restored.drop()
    }

    @Test
    fun transferBetweenRequestsDoesNotReplayTheImport(): Unit = runBlocking {
        withTimeout(10_000) {
            var calls = 0
            val entered = CompletableDeferred<Unit>()
            val allowReply = CompletableDeferred<Unit>()
            val dropping = CompletableDeferred<Unit>()
            val allowDrop = CompletableDeferred<Unit>()
            val next = WasiHttpHandler { request ->
                calls++
                request.body.readAll()
                entered.complete(Unit)
                allowReply.await()
                WasiHttpResponse(body = WasiHttpBody(ByteArrayWasiInput(byteArrayOf(42)), release = {
                    dropping.complete(Unit)
                    allowDrop.await()
                }))
            }
            fun services(policy: String? = "same") = WasiComponents(http = WasiHttp(next = next), servicePolicy = policy)
            val store = Store(config)
            val service = services().httpService(component, store = store)
            try {
                val before = service.captureSnapshot()
                val request = async { service.handle(WasiHttpRequest()) }
                entered.await()
                assertFailsWith<IllegalStateException> { service.awaitIdle() }
                assertFailsWith<SnapshotStateException> { service.captureSnapshot() }
                allowReply.complete(Unit)
                val response = request.await()
                assertFailsWith<SnapshotStateException> { service.captureSnapshot() }
                val drain = async { response.body.readAll() }
                dropping.await()
                assertFailsWith<SnapshotStateException> { service.captureSnapshot() }
                assertFailsWith<IllegalStateException> { service.close() }
                assertTrue(store.job.isActive)
                allowDrop.complete(Unit)
                assertContentEquals(byteArrayOf(42), drain.await())
                response.body.close()
                val bytes = service.captureSnapshot()
                assertFalse(before.contentEquals(bytes))
                assertTrue(store.fuel < config.initialFuel)
                assertFailsWith<SnapshotStateException> { services("different").restoreHttpService(component, bytes, config = config) }
                assertFailsWith<SnapshotStateException> { services().linker().restore(component, bytes, config) }
                assertFailsWith<ComponentLinkException> { services().restoreHttpService(component, bytes, "missing") }
                val restored = services().restoreHttpService(component, bytes, config = config)
                try {
                    assertEquals(1, calls)
                    assertEquals(store.fuel, restored.store.fuel)
                    assertEquals(service.entry, restored.entry)
                    assertContentEquals(bytes, restored.captureSnapshot())
                    val copy = restored.handle(WasiHttpRequest())
                    assertContentEquals(byteArrayOf(42), copy.body.readAll())
                    assertEquals(2, calls)
                    assertTrue(restored.store.fuel < store.fuel)
                    assertContentEquals(bytes, service.captureSnapshot())
                } finally {
                    restored.close()
                }
                assertFalse(restored.store.job.isActive)
                restored.close()
                assertFailsWith<SnapshotStateException> { restored.captureSnapshot() }
            } finally {
                allowReply.complete(Unit)
                allowDrop.complete(Unit)
                service.close()
                store.cancel()
            }
        }
    }

    @Test
    fun failingResponseReleaseDoesNotStrandAnExchange(): Unit = runBlocking {
        withTimeout(10_000) {
            var releases = 0
            val next = WasiHttpHandler {
                it.body.readAll()
                WasiHttpResponse(body = WasiHttpBody(release = {
                    if (++releases == 1) error("response release failed")
                }))
            }
            val host = WasiComponents(http = WasiHttp(next = next), servicePolicy = "next")
            val store = Store(config)
            val service = host.httpService(component, store = store)
            try {
                val abandoned = service.handle(WasiHttpRequest()).body
                assertFailsWith<IllegalStateException> { service.close() }
                val failure = assertFailsWith<IllegalStateException> { abandoned.close() }
                assertEquals("response release failed", failure.message)
                abandoned.close()
                service.captureSnapshot()
                service.handle(WasiHttpRequest()).body.close()
                assertEquals(2, releases)
                service.captureSnapshot()
                service.close()
                assertTrue(store.job.isActive)
            } finally {
                service.close()
                store.cancel()
            }
        }
    }

    @Test
    fun captureAfterRejectedRequestAndAbandonedResponse(): Unit = runBlocking {
        withTimeout(10_000) {
            var releases = 0
            val next = WasiHttpHandler { WasiHttpResponse(body = WasiHttpBody(release = { releases++ })) }
            val host = WasiComponents(http = WasiHttp(next = next), servicePolicy = "next")
            val store = Store(config)
            val service = host.httpService(component, store = store)
            try {
                assertFailsWith<WasiHttpException> { service.handle(WasiHttpRequest("POST")) }
                service.captureSnapshot()
                val response = service.handle(WasiHttpRequest())
                assertEquals(0, releases)
                response.body.close()
                response.body.close()
                assertEquals(1, releases)
                service.captureSnapshot()
            } finally {
                service.close()
                store.cancel()
            }
            val nonportable = host.httpService(component)
            try {
                assertFailsWith<SnapshotStateException> { nonportable.captureSnapshot() }
            } finally {
                nonportable.close()
            }
        }
    }
}
