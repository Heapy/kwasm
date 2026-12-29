package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.*
import kotlin.test.*

internal fun WasiBindings.member(id: String, function: String, release: String = "0.2.12"): ComponentFunction {
    val name = "wasi:$id@$release"
    val provider = interfaces.getValue(name).getValue(function).function
    return ComponentFunction { args ->
        println("kwasm WIT host $name#$function")
        provider.call(args)
    }
}

class Preview2Test {
    private val waits = mutableListOf<ULong>()
    private val target = BufferWasiOutput()
    private val host = Host(WasiComponents(
        WasiConfig(
            arguments = listOf("foo", "-v"),
            environment = mapOf("LANG" to "fr"),
            standardInput = ByteArrayWasiInput("hello".encodeToByteArray()),
            standardOutput = WasiOutput { target.write(it.copyOf(minOf(it.size, 2))) },
            clock = FixedWasiClock(monotonicNanos = 100u),
            random = WasiRandom { it.fill(10) },
        ),
        sleep = { waits.add(it) },
        insecureRandom = WasiRandom { it.fill(21) },
    ))
    private val api = WasiBindings().also { host.preview2(it) }

    private suspend fun call(id: String, function: String, vararg args: Any?) =
        api.member(id, function).call(args.toList())

    @Test
    fun processAndCapabilityDefaults() = runBlocking {
        assertEquals(listOf("foo", "-v"), call("cli/environment", "get-arguments"))
        assertEquals(listOf(listOf("LANG", "fr")), call("cli/environment", "get-environment"))
        assertEquals(option(null), call("cli/environment", "initial-cwd"))
        for (stream in listOf("stdin", "stdout", "stderr")) {
            assertEquals(option(null), call("cli/terminal-$stream", "get-terminal-$stream"))
        }
        assertEquals(100L, call("clocks/monotonic-clock", "now"))
        assertEquals(1L, call("clocks/monotonic-clock", "resolution"))
        assertEquals(time(0uL), call("clocks/wall-clock", "now"))
        assertEquals(time(1uL), call("clocks/wall-clock", "resolution"))
        assertEquals(0x0a0a0a0a0a0a0a0aL, call("random/random", "get-random-u64"))
        val word = 0x1515151515151515L
        assertEquals(word, call("random/insecure", "get-insecure-random-u64"))
        assertEquals(listOf(word, word), call("random/insecure-seed", "insecure-seed"))
        assertEquals(emptyList<Any?>(), call("filesystem/preopens", "get-directories"))
        assertContentEquals(ByteArray(5) { 10 }, call("random/random", "get-random-bytes", 5L) as ByteArray)
        assertFailsWith<ComponentTrap> { call("random/random", "get-random-bytes", -1L) }
        val exit = assertFailsWith<WasiProcessExit> { call("cli/exit", "exit", err()) }
        assertEquals(1u, exit.exitCode)
        assertEquals(255u, assertFailsWith<WasiProcessExit> { call("cli/exit", "exit-with-code", 255) }.exitCode)
    }

    @Test
    fun subscribedInputAndZeroWritesUseTheSamePermitsAsByteTransfers(): Unit = runBlocking {
        val input = call("cli/stdin", "get-stdin") as Input
        val out = call("cli/stdout", "get-stdout") as Output
        val event = call("io/streams", "[method]input-stream.subscribe", input) as Pollable
        try {
            call("io/poll", "[method]pollable.block", event)
            val read = call("io/streams", "[method]input-stream.read", input, 2L) as ComponentVariant
            assertContentEquals("he".encodeToByteArray(), read.value as ByteArray)
            assertEquals(ok(3L), call("io/streams", "[method]input-stream.blocking-skip", input, 8L))
            val zeros = "[method]output-stream.write-zeroes"
            assertFailsWith<ComponentTrap> { call("io/streams", zeros, out, 1L) }
            assertEquals("ok", out.checkWrite().case)
            assertEquals(ok(), call("io/streams", zeros, out, 3L))
            assertEquals(ok(), call("io/streams", "[method]output-stream.blocking-write-zeroes-and-flush", out, 2L))
            assertContentEquals(ByteArray(5), target.bytes())
        } finally {
            event.drop()
            input.drop()
            out.drop()
        }
    }

    @Test
    fun standardStreamsRespectPermitsEofErrorsAndShortWrites() = runBlocking {
        val out = call("cli/stdout", "get-stdout") as Output
        val data = "hello".encodeToByteArray()
        assertFailsWith<ComponentTrap> { out.write(data, false) }
        assertEquals("ok", out.checkWrite().case)
        assertEquals(ok(), out.write(data, false))
        assertEquals(ok(), out.write(data, true))
        assertEquals("hellohello", target.text())
        val input = call("cli/stdin", "get-stdin") as Input
        val value = input.read(9)
        assertContentEquals(data, value.value as ByteArray)
        val closed = err(ComponentVariant("closed"))
        assertEquals(closed, input.read(1))
        input.drop()
        out.drop()
        assertEquals(closed, out.checkWrite())
        val broken = Output(WasiOutput { 0 }, 64)
        val failure = broken.write(data, true)
        val cause = (failure.value as ComponentVariant).value
        assertEquals(option("io"), call("filesystem/types", "filesystem-error-code", cause))
        assertTrue((call("io/error", "[method]error.to-debug-string", cause) as String).isNotBlank())
        assertEquals(closed, broken.checkWrite())
    }

    @Test
    fun timersAndIoArePolledTogether() = runBlocking {
        val clock = "clocks/monotonic-clock"
        val early = call(clock, "subscribe-instant", 127L) as Pollable
        val later = call(clock, "subscribe-duration", 55L) as Pollable
        val stream = call("cli/stdin", "get-stdin") as Input
        val input = stream.subscribe()
        assertEquals(listOf(1), call("io/poll", "poll", listOf(early, input)))
        assertTrue(waits.isEmpty())
        assertEquals(listOf(0, 2), call("io/poll", "poll", listOf(early, later, early)))
        assertEquals(listOf(27uL), waits)
        assertEquals(true, call("io/poll", "[method]pollable.ready", early))
        assertFailsWith<ComponentTrap> { call("io/poll", "poll", emptyList<Pollable>()) }
        input.drop()
        stream.drop()
    }

    @Test
    fun inputPollRacesTimerAndRetainsUnreadBytesForSkipAndBlockingRead() = runBlocking {
        withTimeout(5_000) {
            val source = CompletableDeferred<ByteArray>()
            var calls = 0
            val stream = Input(WasiInput { if (calls++ == 0) source.await() else byteArrayOf() }, 64)
            val sub = stream.subscribe()
            val timeout = call("clocks/monotonic-clock", "subscribe-duration", 3L) as Pollable
            val ready = "[method]pollable.ready"
            assertEquals(false, call("io/poll", ready, sub))
            assertContentEquals(byteArrayOf(), stream.read(8).value as ByteArray)
            assertEquals(listOf(1), call("io/poll", "poll", listOf(sub, timeout)))
            assertEquals(listOf(3uL), waits)
            val blocked = async(start = CoroutineStart.UNDISPATCHED) {
                call("io/poll", "poll", listOf(sub, sub))
            }
            assertFalse(blocked.isCompleted)
            source.complete("abcd".encodeToByteArray())
            assertEquals(listOf(0, 1), blocked.await())
            assertEquals(ok(2L), call("io/streams", "[method]input-stream.skip", stream, 2L))
            assertEquals(true, call("io/poll", ready, sub))
            val read = call("io/streams", "[method]input-stream.blocking-read", stream, 20L) as ComponentVariant
            assertContentEquals("cd".encodeToByteArray(), read.value as ByteArray)
            assertEquals(1, calls)
            assertEquals(true, call("io/poll", ready, sub))
            assertEquals(err(ComponentVariant("closed")), stream.read(1))
            sub.drop()
            stream.drop()
        }
    }

    @Test
    fun deferredOutputStopsPermitsUntilFlushAndDeliversFailuresOnce() = runBlocking {
        withTimeout(5_000) {
            val release = CompletableDeferred<Unit>()
            val bytes = "go".encodeToByteArray()
            val stream = Output(WasiOutput {
                release.await()
                throw WasiFileSystemException(WasiErrno.PIPE)
            }, 32)
            val sub = stream.subscribe()
            assertEquals(ok(32L), stream.checkWrite())
            try {
                assertEquals(ok(), stream.write(bytes, blocking = false))
                assertFalse(release.isCompleted)
                assertEquals(ok(), call("io/streams", "[method]output-stream.flush", stream))
                assertEquals(ok(0L), stream.checkWrite())
                assertEquals(false, call("io/poll", "[method]pollable.ready", sub))
                val ready = async(start = CoroutineStart.UNDISPATCHED) { sub.block() }
                assertFalse(ready.isCompleted)
                release.complete(Unit)
                ready.await()
                val status = call("io/streams", "[method]output-stream.blocking-flush", stream) as ComponentVariant
                assertEquals("last-operation-failed", (status.value as ComponentVariant).case)
                assertEquals(err(ComponentVariant("closed")), stream.checkWrite())
                assertEquals(true, call("io/poll", "[method]pollable.ready", sub))
            } finally {
                release.complete(Unit)
                sub.drop()
                stream.drop()
            }
        }
    }

    @Test
    fun spliceLeavesSourceAloneDuringBackpressure() = runBlocking {
        withTimeout(5_000) {
            val gate = CompletableDeferred<Unit>()
            val output = Output(WasiOutput {
                gate.await()
                target.write(it)
            }, 4)
            var requested = 0
            val input = Input(WasiInput { requested += it; ByteArray(it) { 97 } }, 8)
            val streams = "io/streams"
            assertEquals(ok(4L), output.checkWrite())
            assertEquals(ok(), output.write(byteArrayOf(120), false))
            assertEquals(ok(0L), call(streams, "[method]output-stream.splice", output, input, 8L))
            val blocked = async(start = CoroutineStart.UNDISPATCHED) {
                call(streams, "[method]output-stream.blocking-splice", output, input, 8L)
            }
            assertFalse(blocked.isCompleted)
            assertEquals(0, requested)
            gate.complete(Unit)
            assertEquals(ok(4L), blocked.await())
            assertEquals(4, requested)
            assertEquals(ok(), output.flush(true))
            assertEquals("xaaaa", target.text())
            input.drop()
            output.drop()
        }
    }

    @Test
    fun pollingEofIsVisibleToZeroLengthReadsAndDropCancelsPendingRead() = runBlocking {
        withTimeout(5_000) {
            val input = Input(WasiInput { byteArrayOf() }, 64)
            assertContentEquals(byteArrayOf(), input.read(0).value as ByteArray)
            val eof = input.subscribe()
            assertTrue(eof.ready())
            assertEquals(err(ComponentVariant("closed")), input.read(0))
            eof.drop()
            input.drop()

            val events = mutableListOf<String>()
            val pending = Input(WasiInput {
                try { awaitCancellation() } finally { events.add("cancel") }
            }, 64) { events.add("release") }
            val subscription = pending.subscribe()
            assertFalse(subscription.ready())
            subscription.drop()
            pending.drop()
            assertEquals(listOf("cancel", "release"), events)
        }
    }

    @Test
    fun directoryCapabilitiesRespectRights() = runBlocking {
        val directory = InMemoryFileSystem().root
        val host = Host(WasiComponents(WasiConfig(preopens = listOf(WasiPreopen("/tmp", directory, 0u, 0u)))))
        val b = WasiBindings().also { host.preview2(it) }
        val descriptor = host.directories().single().first() as Descriptor
        val types = "filesystem/types"
        assertEquals(err("not-permitted"), b.member(types, "[method]descriptor.stat").call(listOf(descriptor)))
        assertEquals(err("is-directory"), b.member(types, "[method]descriptor.read-via-stream").call(listOf(descriptor, 0L)))
        descriptor.drop()
        assertEquals(0, host.descriptors)
    }
}
