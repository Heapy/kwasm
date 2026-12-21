package io.heapy.kwasm.tck

import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.wasi.*
import io.heapy.kwasm.wasi.components.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.test.*

internal interface ComponentPeer {
    suspend fun send(bytes: ByteArray)
    suspend fun receive(size: Int): ByteArray
    fun close()
}

/** One bounded byte channel for each direction. The driver supplies input only at a write operation. */
private class Exchange : WasiInput, WasiOutput {
    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    private var current = ByteArray(0)
    private var offset = 0
    private var total = 0
    private val log = BufferWasiOutput.bounded(8192)

    override suspend fun write(bytes: ByteArray): Int {
        require(bytes.size <= 1_048_576 - total) { "component fixture exceeded output bound" }
        total += bytes.size
        if (log.size + bytes.size <= 8192) log.write(bytes)
        if (bytes.isNotEmpty()) chunks.send(bytes.copyOf())
        return bytes.size
    }

    override suspend fun read(maximumBytes: Int): ByteArray {
        if (maximumBytes == 0) return ByteArray(0)
        if (offset == current.size) {
            current = chunks.receiveCatching().getOrNull() ?: return ByteArray(0)
            offset = 0
        }
        val count = minOf(current.size - offset, maximumBytes)
        return current.copyOfRange(offset, offset + count).also { offset += count }
    }

    suspend fun expect(expected: String, label: String) {
        val bytes = expected.encodeToByteArray()
        var pos = 0
        while (pos < bytes.size) {
            val part = read(bytes.size - pos)
            check(part.isNotEmpty()) { "premature EOF on $label at byte $pos" }
            assertContentEquals(bytes.copyOfRange(pos, pos + part.size), part, label)
            pos += part.size
        }
    }

    suspend fun port(): Int {
        expect("127.0.0.1:", "listen address")
        val digits = StringBuilder()
        while (true) {
            val byte = read(1).single().toInt().toChar()
            if (byte == '\n') break
            require(byte.isDigit() && digits.length < 5)
            digits.append(byte)
        }
        return digits.toString().toInt().also { require(it in 1..65535) }
    }

    fun close() { chunks.close() }
    fun text() = log.bytes().decodeToString()
    suspend fun expectEnd(label: String) {
        check(read(1).isEmpty()) { "unconsumed $label bytes in ${text()}" }
    }
}

/** These generated WIT templates check every imported interface. Their placeholder exports are never called. */
private suspend fun linkStableWorlds(read: (String) -> ByteArray) {
    val worlds = read("worlds/manifest.txt").decodeToString(throwOnInvalidSequence = true).trimEnd().lines()
    assertEquals(8, worlds.toSet().size)
    fun interfaces(text: String) = text.substringAfter('=').split(',').filter(String::isNotEmpty).toSet()
    val abiNames = listOf("sync", "callback")
    for (world in worlds) {
        val columns = world.split(' ')
        val name = columns[1]
        val slug = name.removePrefix("wasi:").removeSuffix("@0.3.3").replace('/', '-')
        require(slug.matches(Regex("[a-z]+-[a-z]+")))
        for (abi in abiNames) {
            val component = Component.decode(read("worlds/$slug-$abi.wasm"))
            assertEquals(interfaces(columns[2]), component.imports, name)
            assertEquals(interfaces(columns[3]), component.exports, name)
            val store = Store()
            try {
                WasiComponents(preview2 = false).linker().instantiate(component, store).close()
            } finally {
                store.cancel()
            }
            println("kwasm WIT link $name $abi")
        }
    }
}

internal suspend fun verifyComponents(
    minor: Int,
    read: (String) -> ByteArray,
    connect: suspend (Int) -> ComponentPeer,
) {
    if (minor == 3) linkStableWorlds(read)
    val cases = componentCases(read("p$minor.json").decodeToString(throwOnInvalidSequence = true), minor)
    val official = cases.count { it.digest != null }
    assertEquals(if (minor == 3) 44 else 0, official)
    val failures = mutableListOf<String>()
    for (case in cases) {
        val stdout = Exchange()
        val stderr = Exchange()
        try {
            withTimeout(60_000L) {
                val bytes = read(case.name)
                case.digest?.let { assertEquals(it, sha256(bytes).toHexString(), case.name) }
                val component = Component.decode(bytes)
                assertEquals(case.imports, component.imports, case.name)
                assertTrue(case.entry in component.exports)
                val preopens = case.root?.let { folder ->
                    require(folder == "fs-tests.dir")
                    val fs = InMemoryFileSystem()
                    for (name in listOf("a.txt", "b.txt")) fs.writeFile(name, read("$folder/$name"))
                    listOf(WasiPreopen(".", fs.root))
                }.orEmpty()
                val stdin = Exchange()
                val config = WasiConfig(
                    arguments = listOf(case.name) + case.arguments,
                    environment = case.environment, standardInput = stdin, standardOutput = stdout,
                    standardError = stderr, preopens = preopens,
                )
                val store = Store()
                try {
                    if (case.world == "wasi:cli/command") {
                        case.command(component, store, config, stdin, stdout, stderr, connect)
                    } else {
                        case.service(component, store, config)
                        stdout.close()
                        stderr.close()
                    }
                    stdout.expectEnd("stdout")
                    stderr.expectEnd("stderr")
                } finally {
                    store.cancel()
                }
            }
            println("kwasm WASI 0.$minor PASS ${case.name} ${case.entry}")
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            failures.add("${case.name} ${case.entry} ${failure.stackTraceToString().take(1200)} " +
                "stdout=${stdout.text()} stderr=${stderr.text()}")
        }
    }
    val passed = cases.size - failures.size
    println("kwasm WASI 0.$minor corpus: $passed/${cases.size} passed, $official upstream, 0 skipped")
    if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
}

private suspend fun ComponentCase.command(
    component: Component,
    store: Store,
    config: WasiConfig,
    input: Exchange,
    stdout: Exchange,
    stderr: Exchange,
    connect: suspend (Int) -> ComponentPeer,
) = coroutineScope {
    val peers = mutableMapOf<String, ComponentPeer>()
    var writes = operations.count { it is Operation.Write }
    if (writes == 0) input.close()
    val network = if (imports.any { it.startsWith("wasi:sockets/") }) WasiNetwork(timeoutMillis = 15_000) else null
    val job = async {
        try {
            WasiComponents(config, network = network).run(component, entry, store)
        } finally {
            stdout.close()
            stderr.close()
        }
    }
    try {
        for (op in operations) {
            when (op) {
                is Operation.Write -> {
                    input.write(op.data.encodeToByteArray())
                    if (--writes == 0) input.close()
                }
                is Operation.Read -> (if (op.stream == "stdout") stdout else stderr).expect(op.data, op.stream)
                is Operation.Connect -> peers[op.id] = connect(stdout.port())
                is Operation.Send -> peers.getValue(op.id).send(op.data.encodeToByteArray())
                is Operation.Receive -> {
                    val bytes = op.data.encodeToByteArray()
                    assertContentEquals(bytes, peers.getValue(op.id).receive(bytes.size))
                }
                else -> error("invalid command operation $op")
            }
        }
        assertEquals(exitCode, job.await(), name)
        input.expectEnd("stdin")
    } finally {
        input.close()
        peers.values.forEach { it.close() }
        job.cancel()
    }
}

private suspend fun ComponentCase.service(component: Component, store: Store, config: WasiConfig) {
    val http = if (world == "wasi:http/middleware") WasiHttp(
        next = WasiHttpHandler { request ->
            assertEquals("GET", request.method)
            request.body.readAll()
            delay(1)
            WasiHttpResponse(body = WasiHttpBody("next".encodeToByteArray()))
        },
        client = WasiHttpHandler { request ->
            assertEquals("POST", request.method)
            WasiHttpResponse(201, body = WasiHttpBody(request.body.readAll()))
        },
    ) else WasiHttp()
    val service = WasiComponents(config, http = http).httpService(component, entry, store)
    var closed = false
    try {
        assertEquals(entry, service.entry)
        for (op in operations) when (op) {
            is Operation.Request -> {
                val request = WasiHttpRequest(
                    op.method, op.path, headers = op.headers.map { it.key to it.value.encodeToByteArray() },
                    body = WasiHttpBody(op.body.encodeToByteArray()),
                )
                val response = service.handle(request)
                val body = response.body.readAll()
                assertEquals(op.status, response.status, op.path)
                op.expectedBody?.let { assertContentEquals(it.encodeToByteArray(), body, op.path) }
                for ((name, value) in op.expectedHeaders) {
                    assertTrue(response.headers.any { (key, bytes) ->
                        name.equals(key, ignoreCase = true) && bytes.contentEquals(value.encodeToByteArray())
                    }, "missing HTTP response header $name")
                }
            }
            Operation.Kill -> {
                service.close()
                closed = true
            }
            else -> error("invalid HTTP operation $op")
        }
        assertTrue(closed)
        assertEquals(0, exitCode)
    } finally {
        if (!closed) service.close()
    }
}
