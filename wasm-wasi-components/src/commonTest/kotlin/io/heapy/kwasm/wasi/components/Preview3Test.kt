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
    fun independentRandomSourcesSeedAndControlledTimer() = runBlocking {
        val host = Host(WasiComponents(
            WasiConfig(clock = FixedWasiClock(999u, 42u), random = WasiRandom { it.fill(10) }),
            insecureRandom = WasiRandom { it.fill(21) },
            sleep = { nanos -> assertEquals(3uL, nanos) },
        ))
        val b = WasiBindings().also { host.preview3(it) }
        suspend fun call(id: String, fn: String, vararg args: Any?) =
            b.member(id, fn, "0.3.3").call(args.toList())
        assertEquals(42L, call("clocks/monotonic-clock", "now"))
        assertEquals(time(999uL), call("clocks/system-clock", "now"))
        call("clocks/monotonic-clock", "wait-until", 45L)
        val secure = call("random/random", "get-random-u64")
        val insecure = call("random/insecure", "get-insecure-random-u64")
        assertNotEquals(secure, insecure)
        assertEquals(listOf(insecure, insecure), call("random/insecure-seed", "get-insecure-seed"))
    }
}
