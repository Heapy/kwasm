package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.test.*

class Preview3Test {
    private class Input : ComponentStream {
        val chunks = Channel<List<Any?>>(1)
        var closed = false
        override suspend fun read(maxElements: Int): List<Any?>? = chunks.receiveCatching().getOrNull()
        override suspend fun drop() { closed = true }
    }

    @Test
    fun stdoutProgressPrecedesFutureAndErrorsKeepTheirType() = runBlocking {
        withTimeout(5000) {
            val input = Input()
            val output = CompletableDeferred<String>()
            val host = Host(WasiComponents())
            val future = host.writeBytes(input, WasiOutput {
                output.complete(it.decodeToString())
                it.size
            }, ::cliFailure)
            input.chunks.send("ready".encodeToByteArray().elements())
            assertEquals("ready", output.await())
            assertFalse(input.closed)
            input.chunks.close()
            assertEquals(ok(), future.await())
            assertTrue(input.closed)

            val bad = Input()
            bad.chunks.send(listOf(1))
            val failed = host.writeBytes(bad, WasiOutput { throw WasiFileSystemException(WasiErrno.PIPE) }, ::cliFailure)
            assertEquals(err("pipe"), failed.await())
            assertTrue(bad.closed)
        }
    }

    @Test
    fun streamEofAndEarlyCloseResolveTheStatus() = runBlocking {
        val source = Host(WasiComponents()).readBytes(ByteArrayWasiInput(byteArrayOf(1)), ::cliFailure)
        val stream = source[0] as ComponentStream
        assertEquals(listOf<Any?>(1), stream.read(8))
        assertNull(stream.read(3))
        assertEquals(ok(), (source[1] as ComponentFuture).await())
        stream.drop()
    }

    @Test
    fun randomByteRequestsUseUnsignedShortReadsOnlyForPreview3() = runBlocking {
        var calls = 0
        fun source(value: Byte) = WasiRandom {
            calls++
            assertTrue(it.isNotEmpty())
            it.fill(value)
        }
        val host = WasiComponents(
            WasiConfig(limits = WasiLimits(maxTransferBytes = 17), random = source(3)),
            insecureRandom = source(9),
        )
        val bindings = host.bindings()
        for ((id, method, value) in listOf(
            Triple("random/random", "get-random-bytes", 3),
            Triple("random/insecure", "get-insecure-random-bytes", 9),
        )) {
            val current = bindings.member(id, method, "0.3.3")
            for (limit in listOf(-1L, Long.MIN_VALUE, 18L, 17L, 1L, 0L)) {
                val data = current.call(listOf(limit)) as ByteArray
                assertContentEquals(ByteArray(minOf(limit.toULong(), 17uL).toInt()) { value.toByte() }, data)
            }
            assertFailsWith<ComponentTrap> { bindings.member(id, method).call(listOf(18L)) }
        }
        assertEquals(10, calls)
        val zero = WasiComponents(WasiConfig(limits = WasiLimits(maxTransferBytes = 0))).bindings()
            .member("random/random", "get-random-bytes", "0.3.3")
        assertContentEquals(byteArrayOf(), zero.call(listOf(0L)) as ByteArray)
        assertFailsWith<ComponentTrap> { zero.call(listOf(1L)) }
        Unit
    }

    @Test
    fun independentRandomSourcesSeedAndControlledTimer() = runBlocking {
        val host = Host(WasiComponents(
            WasiConfig(clock = FixedWasiClock(999u, 42u), random = WasiRandom { it.fill(10) }),
            insecureRandom = WasiRandom { it.fill(21) },
            sleep = { nanos -> assertEquals(3uL, nanos) },
        ))
        val b = WasiBindings().also { host.preview3(it) }
        suspend fun call(id: String, fn: String, vararg args: Any?) =
            b.member(id, fn, "0.3.3").call(args.toList())
        assertEquals(255u, assertFailsWith<WasiProcessExit> { call("cli/exit", "exit-with-code", 255) }.exitCode)
        assertEquals(42L, call("clocks/monotonic-clock", "now"))
        assertEquals(time(999uL), call("clocks/system-clock", "now"))
        call("clocks/monotonic-clock", "wait-until", 45L)
        val secure = call("random/random", "get-random-u64")
        val insecure = call("random/insecure", "get-insecure-random-u64")
        assertNotEquals(secure, insecure)
        assertEquals(listOf(insecure, insecure), call("random/insecure-seed", "get-insecure-seed"))
    }
}
