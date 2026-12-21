package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

internal fun WasiBindings.member(id: String, function: String, release: String = "0.2.12"): ComponentFunction =
    interfaces.getValue("wasi:$id@$release").getValue(function).function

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
    ))
    private val api = WasiBindings().also { host.preview2(it) }

    private suspend fun call(id: String, function: String, vararg args: Any?) =
        api.member(id, function).call(args.toList())

    @Test
    fun processAndCapabilityDefaults() = runBlocking {
        assertEquals(listOf("foo", "-v"), call("cli/environment", "get-arguments"))
        assertEquals(listOf(listOf("LANG", "fr")), call("cli/environment", "get-environment"))
        assertEquals(option(null), call("cli/terminal-stdout", "get-terminal-stdout"))
        assertEquals(emptyList<Any?>(), call("filesystem/preopens", "get-directories"))
        assertContentEquals(ByteArray(5) { 10 }, call("random/random", "get-random-bytes", 5L) as ByteArray)
        assertFailsWith<ComponentTrap> { call("random/random", "get-random-bytes", -1L) }
        val exit = assertFailsWith<WasiProcessExit> { call("cli/exit", "exit", err()) }
        assertEquals(1u, exit.exitCode)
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
