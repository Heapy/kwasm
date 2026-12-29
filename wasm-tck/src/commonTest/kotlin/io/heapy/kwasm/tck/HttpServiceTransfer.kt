package io.heapy.kwasm.tck

import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.wasi.*
import io.heapy.kwasm.wasi.components.*
import kotlin.test.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

/** Freeze a live service between two different requests. No compiler or profile follows the image. */
internal suspend fun verifyHttpServiceTransfers(
    read: (String) -> ByteArray,
    input: (String) -> ByteArray?,
    output: (String, ByteArray) -> Unit,
) {
    for ((minor, file) in listOf(2 to "kotlin-proxy.wasm", 3 to "http-service-echo.wasm")) {
        // Three exchanges plus encode, cold restore and independent checks of both images.
        withTimeout(3 * 60_000L) {
            val cases = componentCases(read("p$minor.json").decodeToString(throwOnInvalidSequence = true), minor)
            val guest = cases.single { it.name == file }
            val module = read(file)
            guest.digest?.let { assertEquals(it, sha256(module).toHexString()) }
            val component = Component.decode(module)
            val settings = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 100_000_000L)
            val events = Channel<String>(Channel.UNLIMITED)
            fun drain() = buildList {
                while (true) add(events.tryReceive().getOrNull() ?: break)
            }
            fun host() = WasiComponents(
                WasiConfig(clock = FixedWasiClock(), random = WasiRandom { it.fill(23) }),
                insecureRandom = WasiRandom { it.fill(72) },
            ).observeCalls { events.trySend(it).getOrThrow() }
            val store = Store(settings)
            try {
                val source = host().httpService(component, guest.entry, store)
                val bytes: ByteArray
                val remaining: Long
                val expected: ByteArray
                val imports: List<String>
                val fields: ReplyFields
                try {
                    exchange(source, "first")
                    bytes = source.captureSnapshot()
                    remaining = store.fuel
                    assertTrue(drain().isNotEmpty())
                    fields = exchange(source, "second request")
                    expected = source.captureSnapshot()
                    imports = drain()
                } finally {
                    source.close()
                }
                val name = "http-p$minor.bin"
                val external = input(name)
                if (external != null) assertContentEquals(bytes, external, file)
                assertTrue(imports.isNotEmpty() && remaining < settings.initialFuel)
                assertTrue(drain().isEmpty())
                val target = host().restoreHttpService(component, external ?: bytes, guest.entry, settings)
                try {
                    assertContentEquals(bytes, target.captureSnapshot(), file)
                    assertEquals(remaining, target.store.fuel)
                    assertTrue(drain().isEmpty())
                    assertEquals(fields, exchange(target, "second request"))
                    assertEquals(imports, drain())
                    assertTrue(target.store.fuel < remaining)
                    assertEquals(store.fuel, target.store.fuel)
                    assertContentEquals(expected, target.captureSnapshot(), file)
                    assertTrue(drain().isEmpty())
                    val trace = sha256(imports.joinToString("\n").encodeToByteArray()).toHexString()
                    println("kwasm $name transfer: $file sha256=${sha256(module).toHexString()} " +
                        "fuel=$remaining,${target.store.fuel} calls=${imports.size}/$trace final=${sha256(expected).toHexString()}")
                } finally {
                    target.close()
                }
                output(name, bytes)
                if (external != null) println("kwasm $name snapshot: restored external bytes")
            } finally {
                events.close()
                store.cancel()
            }
        }
    }
}

private data class ReplyFields(
    val headers: List<Pair<String, String>>,
    val trailers: List<Pair<String, String>>?,
)

private fun WasiHttpFields.values() = map { (key, bytes) -> key to bytes.toHexString() }

private suspend fun exchange(service: WasiHttpService, message: String): ReplyFields {
    val payload = message.encodeToByteArray()
    val reply = service.handle(WasiHttpRequest("POST", "/echo", body = WasiHttpBody(payload)))
    val fields = try {
        assertEquals(200, reply.status)
        assertFailsWith<SnapshotStateException> { service.captureSnapshot() }
        assertContentEquals(payload, reply.body.readAll())
        ReplyFields(reply.headers.values(), reply.body.trailers()?.values())
    } finally {
        reply.body.close()
    }
    service.awaitIdle()
    return fields
}
