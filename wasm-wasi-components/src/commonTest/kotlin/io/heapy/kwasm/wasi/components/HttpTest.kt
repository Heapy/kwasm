package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.*
import kotlin.test.*

class HttpTest {
    private fun body(value: String) = WasiHttpBody(value.encodeToByteArray())
    private fun field(value: String) = listOf("X-Example" to value.encodeToByteArray())

    @Test
    fun middlewareMovesStreamingRequestsAndResponsesThroughBothImports() = runBlocking {
        withTimeout(5000) {
            var reads = 0
            var releases = 0
            val client = WasiHttpHandler { request ->
                assertEquals("POST", request.method)
                assertEquals("/upload?q=1", request.pathWithQuery)
                assertEquals("one", request.headers.single().second.decodeToString())
                assertEquals(20uL, request.options?.connect)
                yield()
                WasiHttpResponse(201, field("two"), request.body)
            }
            val next = WasiHttpHandler { request ->
                assertEquals("GET", request.method)
                WasiHttpResponse(body = body("next"))
            }
            val http = WasiHttp(client = client, next = next)
            val host = WasiComponents(http = http, preview2 = false)
            val component = Component.decode(middlewareFixture())
            assertEquals(setOf("wasi:http/handler@0.3.3"), component.exports)
            val service = host.httpService(component)
            try {
                assertEquals("next", service.handle(WasiHttpRequest()).body.readAll().decodeToString())
                val data = WasiHttpBody(
                    source = WasiInput { if (reads++ < 10) byteArrayOf(42) else byteArrayOf() },
                    finish = { field("end") },
                    release = { releases++ },
                )
                val response = service.handle(WasiHttpRequest("POST", "/upload?q=1", headers = field("one"),
                    body = data, options = WasiHttpOptions(connect = 20uL)))
                assertEquals(201, response.status)
                assertEquals(0, reads)
                assertEquals("two", response.headers.single().second.decodeToString())
                assertContentEquals(ByteArray(10) { 42 }, response.body.readAll())
                assertEquals("end", response.body.trailers()!!.single().second.decodeToString())
                assertEquals(1, releases)
            } finally { service.close() }

            val isolated = WasiComponents().httpService(component)
            try {
                val failure = assertFailsWith<WasiHttpException> { isolated.handle(WasiHttpRequest("POST")) }
                assertEquals("HTTP-request-denied", failure.error.case)
            } finally { isolated.close() }
            assertFailsWith<ComponentLinkException> { WasiComponents(preview3 = false).httpService(component) }
            Unit
        }
    }

    @Test
    fun hostOperationLimitUnwindsTransferredStreamsAndBodies() = runBlocking {
        withTimeout(5_000) {
            val releases = mutableListOf<String>()
            val client = WasiHttpHandler {
                // The client call itself holds the only permit. No producer can start.
                val host = Host(WasiComponents())
                val source = object : ComponentStream {
                    override suspend fun read(maxElements: Int) = fail("rejected producer ran")
                    override suspend fun drop() { releases.add("stream") }
                }
                val descriptor = Descriptor(InMemoryFileSystem().root, null, 0uL, 0uL, emptySet()) {
                    releases.add("descriptor")
                }
                assertFailsWith<ComponentTrap> { host.fileOutput(descriptor, source, 0) }
                descriptor.drop()
                val message = WasiHttp().reply(WasiHttpResponse(body = WasiHttpBody(release = { releases.add("body") })))
                val receiver = object : ComponentFuture {
                    override suspend fun await() = fail("rejected receiver ran")
                    override suspend fun drop() { releases.add("receiver") }
                }
                assertFailsWith<ComponentTrap> { message.consumeBody(receiver) }
                val incoming = IncomingBody(WasiHttpBody(release = { releases.add("incoming") }))
                assertFailsWith<ComponentTrap> { incoming.finish(WasiHttp()) }
                WasiHttpResponse()
            }
            val component = Component.decode(middlewareFixture(), ComponentLimits(maxTasks = 1))
            val service = WasiComponents(http = WasiHttp(client = client)).httpService(component)
            try {
                service.handle(WasiHttpRequest("POST")).body.close()
            } finally { service.close() }
            assertEquals(listOf("stream", "descriptor", "receiver", "body", "incoming"), releases)
        }
    }

    @Test
    fun trailerFailureReachesBothSidesAndCannotPrecedeEof() = runBlocking {
        withTimeout(5000) {
            val failure = ComponentVariant("HTTP-protocol-error")
            val body = WasiHttpBody(
                source = ByteArrayWasiInput(byteArrayOf(7)),
                finish = { throw WasiHttpException(failure) },
            )
            val message = WasiHttp().reply(WasiHttpResponse(body = body))
            val sent = message.pair()[1] as ComponentFuture
            val (stream, trailers) = message.consumeBody(object : ComponentFuture {
                override suspend fun await(): Any? = ok()
            })
            val reader = stream as ComponentStream
            val tail = async(start = CoroutineStart.UNDISPATCHED) { (trailers as ComponentFuture).await() }
            val tx = async(start = CoroutineStart.UNDISPATCHED) { sent.await() }
            assertEquals(listOf<Any?>(7), reader.read(1))
            assertFalse(tail.isCompleted)
            assertFalse(tx.isCompleted)
            assertNull(reader.read(1))
            assertEquals(err(failure), tail.await())
            assertEquals(err(failure), tx.await())
        }
    }

    @Test
    fun droppingTrailersFirstLetsTheStreamRunToEofAndReleasesItOnce() = runBlocking {
        withTimeout(5_000) {
            var releases = 0
            val body = WasiHttpBody(ByteArrayWasiInput(byteArrayOf(42)), release = { releases++ })
            val services = WasiComponents()
            val message = services.http.reply(WasiHttpResponse(body = body))
            val receiver = object : ComponentFuture { override suspend fun await(): Any? = ok() }
            val (stream, trailers) = services.bindings()
                .member("http/types", "[static]response.consume-body", "0.3.3")
                .call(listOf(message, receiver)) as List<*>
            (trailers as ComponentFuture).drop()
            assertEquals(0, releases)
            val reader = stream as ComponentStream
            assertEquals(listOf<Any?>(42), reader.read(1))
            assertNull(reader.read(1))
            reader.drop()
            assertEquals(1, releases)
        }
    }

    @Test
    fun requestOptionsAreChildrenUntilDroppedButCopiesAndConsumedViewsRemainValid() = runBlocking {
        val http = WasiHttp()
        val bindings = WasiComponents(http = http).bindings()
        suspend fun options(request: HttpMessage): HttpOptions {
            val get = bindings.member("http/types", "[method]request.get-options", "0.3.3")
            return (get.call(listOf(request)) as ComponentVariant).value as HttpOptions
        }
        var released = 0
        fun request() = http.incoming(WasiHttpRequest(
            body = WasiHttpBody(release = { released++ }),
            options = WasiHttpOptions(connect = 5uL),
        ))
        val first = request()
        val view = options(first)
        val clone = view.copy()
        assertEquals(err(ComponentVariant("immutable")), view.set(WasiHttpOptions()))
        assertFailsWith<ComponentTrap> { first.request() }
        view.drop()
        first.request().body.close()
        assertEquals(5uL, clone.values.connect)
        assertEquals(ok(), clone.set(WasiHttpOptions()))
        clone.drop()

        val second = request()
        val child = options(second)
        assertFailsWith<ComponentTrap> { second.drop() }
        child.drop()
        assertEquals(2, released)

        val third = request()
        val live = options(third)
        val (stream, trailers) = third.consumeBody(object : ComponentFuture {
            override suspend fun await(): Any? = ok()
        })
        assertEquals(5uL, live.values.connect)
        live.drop()
        (stream as ComponentStream).drop()
        (trailers as ComponentFuture).drop()
        assertEquals(3, released)
    }

    @Test
    fun fieldUpdatesAreAtomicBoundedAndPreserveWireOrder() {
        val fields = HttpFields(WasiHttp(maxHeaderBytes = 16))
        val bytes = byteArrayOf(42)
        fields.change("X", listOf(bytes))
        fields.change("x", listOf("ok".encodeToByteArray()), append = true)
        bytes[0] = 0
        assertEquals(listOf("X", "X"), fields.list().map { it.first })
        assertEquals(42, fields.get("x").first().single().toInt())
        assertEquals(err(ComponentVariant("size-exceeded")), fieldsOp { fields.change("x", listOf(ByteArray(17) { 42 })) })
        assertEquals(err(ComponentVariant("invalid-syntax")), fieldsOp { fields.change("X", listOf(byteArrayOf(13, 10))) })
        assertEquals(err(ComponentVariant("immutable")), fieldsOp { fields.copy(true).delete("x") })
        assertEquals(err(ComponentVariant("forbidden")), fieldsOp { fields.delete("Connection") })
        assertEquals(2, fields.take("x").size)
        assertFalse(fields.has("X"))
    }

    @Test
    fun contentLengthLimitsEarlyCloseAndCancellationReleaseTheBodyOnce() = runBlocking {
        var releases = 0
        val http = WasiHttp(maxBodyBytes = 3)
        val size = http.incoming(WasiHttpRequest(body = body("abcd"))).request()
        val failure = assertFailsWith<WasiHttpException> { size.body.readAll() }
        assertEquals(ComponentVariant("HTTP-request-body-size", option(3L)), failure.error)
        val header = listOf("Content-Length" to byteArrayOf(51))
        val response = http.reply(WasiHttpResponse(200, header, body("x"))).response()
        val truncated = assertFailsWith<WasiHttpException> { response.body.readAll() }
        assertEquals("HTTP-response-incomplete", truncated.error.case)
        val interrupted = http.reply(WasiHttpResponse(body = WasiHttpBody(
            source = WasiInput { awaitCancellation() }, release = { releases++ },
        )))
        val (message, sent) = interrupted.pair()
        val stream = (message as HttpMessage).response().body
        val job = launch(start = CoroutineStart.UNDISPATCHED) { stream.read(8) }
        job.cancelAndJoin()
        stream.close()
        assertEquals(err(ComponentVariant("connection-terminated")), (sent as ComponentFuture).await())
        assertEquals(1, releases)
        val broken = http.reply(WasiHttpResponse(body = WasiHttpBody(
            source = WasiInput { httpFailure("connection-terminated") }, release = { releases++ },
        )))
        val (reader, status) = broken.consumeBody(object : ComponentFuture {
            override suspend fun await(): Any? = ok()
        })
        assertNull((reader as ComponentStream).read(32))
        assertEquals(err(ComponentVariant("connection-terminated")), (status as ComponentFuture).await())
        assertEquals(2, releases)
    }

    private suspend fun WasiBindings.httpType(id: String, vararg args: Any?): Any? =
        member("http/types", if (id.startsWith('[') || '.' !in id) id else "[method]$id").call(args.toList())

    @Test
    fun preview2FieldCopiesAndIncomingHeadersKeepTheirOwnMutability(): Unit = runBlocking {
        val services = WasiComponents()
        val b = services.bindings()
        val name = "X-Example"
        val first = "first".encodeToByteArray()
        val later = "later".encodeToByteArray()
        val result = b.httpType("[static]fields.from-list", listOf(listOf(name, first))) as ComponentVariant
        val fields = result.value as HttpFields
        assertEquals(ok(), b.httpType("fields.append", fields, "x-example", later))
        assertEquals(true, b.httpType("fields.has", fields, "X-EXAMPLE"))
        val entries = b.httpType("fields.entries", fields) as List<*>
        assertEquals(listOf(name, name), entries.map { (it as List<*>).first() })
        val clone = b.httpType("fields.clone", fields) as HttpFields
        assertEquals(ok(), b.httpType("fields.set", fields, name, listOf(later)))
        assertEquals(ok(), b.httpType("fields.delete", fields, name))
        assertEquals(false, b.httpType("fields.has", fields, name))
        val values = b.httpType("fields.get", clone, name) as List<*>
        assertContentEquals(first, values[0] as ByteArray)
        assertContentEquals(later, values[1] as ByteArray)
        val out = b.httpType("[constructor]outgoing-response", clone) as Outgoing
        assertEquals(200, b.httpType("outgoing-response.status-code", out))
        val view = b.httpType("outgoing-response.headers", out) as HttpFields
        assertEquals(err(ComponentVariant("immutable")), b.httpType("fields.delete", view, name))
        assertFailsWith<ComponentTrap> { out.move() }
        view.drop()
        out.drop()
        fields.drop()

        val req = Incoming(services.http.incoming(WasiHttpRequest(method = "PUT", authority = "localhost:42")))
        assertEquals(ComponentVariant("put"), b.httpType("incoming-request.method", req))
        assertEquals(option(ComponentVariant("HTTP")), b.httpType("incoming-request.scheme", req))
        assertEquals(option("localhost:42"), b.httpType("incoming-request.authority", req))
        req.drop()
        val cause = ComponentVariant("connection-terminated")
        assertEquals(option(cause), b.httpType("http-error-code", IoFailure(WasiHttpException(cause))))
        assertEquals(option(null), b.httpType("http-error-code", IoFailure(IllegalStateException())))
    }

    @Test
    fun preview2WaitsForResponseThenFinishesTrailersAndRejectsDuplicateGet() = runBlocking {
        withTimeout(5000) {
            val client = WasiHttpHandler { request ->
                assertEquals("POST", request.method)
                assertEquals("localhost", request.authority)
                assertEquals("https", request.scheme)
                assertEquals("/path?x=1", request.pathWithQuery)
                assertEquals(WasiHttpOptions(5uL, 7uL, 11uL), request.options)
                assertEquals("body", request.body.readAll().decodeToString())
                assertEquals("sent", request.body.trailers()!!.single().second.decodeToString())
                WasiHttpResponse(body = WasiHttpBody(byteArrayOf(5), field("seen")))
            }
            val host = WasiComponents(http = WasiHttp(client = client), preview3 = false)
            val b = host.bindings()
            val out = b.httpType("[constructor]outgoing-request", HttpFields(host.http)) as Outgoing
            val view = b.httpType("outgoing-request.headers", out) as HttpFields
            assertTrue(view.list().isEmpty())
            view.drop()
            for ((key, value) in listOf(
                "method" to ComponentVariant("post"), "path-with-query" to option("/path?x=1"),
                "scheme" to option(ComponentVariant("HTTPS")), "authority" to option("localhost"),
            )) {
                assertEquals(ok(), b.httpType("outgoing-request.set-$key", out, value))
                assertEquals(value, b.httpType("outgoing-request.$key", out))
            }
            assertEquals(err(), b.httpType("outgoing-request.set-authority", out, option("bad port:zzz")))
            val options = b.httpType("[constructor]request-options") as HttpOptions
            for ((key, nanos) in listOf("connect" to 5L, "first-byte" to 7L, "between-bytes" to 11L)) {
                val field = "$key-timeout"
                assertEquals(option(null), b.httpType("request-options.$field", options))
                assertEquals(ok(), b.httpType("request-options.set-$field", options, option(nanos)))
                assertEquals(option(nanos), b.httpType("request-options.$field", options))
            }
            val body = (b.httpType("outgoing-request.body", out) as ComponentVariant).value as OutgoingBody
            val input = b.member("http/outgoing-handler", "handle").call(listOf(out, option(options))) as ComponentVariant
            val future = input.value as HttpFuture
            assertEquals(option(null), b.httpType("future-incoming-response.get", future))
            val subscription = b.httpType("future-incoming-response.subscribe", future) as Pollable
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                b.member("io/poll", "poll").call(listOf(listOf(subscription)))
            }
            val sink = body.open(20).value as Output
            assertEquals(ok(), sink.write("body".encodeToByteArray(), true))
            assertFailsWith<ComponentTrap> { body.finish(null) }
            sink.drop()
            assertEquals(ok(), body.finish(HttpFields(host.http).loadHost(field("sent"), true)))
            assertEquals(listOf(0), pending.await())
            subscription.drop()
            val ready = (b.httpType("future-incoming-response.get", future) as ComponentVariant).value as ComponentVariant
            val incoming = (ready.value as ComponentVariant).value as Incoming
            assertEquals(option(err()), future.get())
            future.drop()
            assertEquals(200, b.httpType("incoming-response.status", incoming))
            val headers = b.httpType("incoming-response.headers", incoming) as HttpFields
            assertTrue(headers.list().isEmpty())
            headers.drop()
            val consume = b.httpType("incoming-response.consume", incoming) as ComponentVariant
            val contents = consume.value as IncomingBody
            assertEquals(err(), incoming.consume())
            val stream = contents.open(42).value as Input
            assertContentEquals(byteArrayOf(5), stream.read(10).value as ByteArray)
            assertFailsWith<ComponentTrap> { contents.finish(host.http) }
            stream.drop()
            val trailers = b.httpType("[static]incoming-body.finish", contents) as HttpFuture
            val signal = b.httpType("future-trailers.subscribe", trailers) as Pollable
            signal.block()
            signal.drop()
            val outer = (b.httpType("future-trailers.get", trailers) as ComponentVariant).value as ComponentVariant
            val value = (outer.value as ComponentVariant).value as ComponentVariant
            val fields = value.value as HttpFields
            assertEquals("seen", fields.get("x-example").single().decodeToString())
            fields.drop()
            trailers.drop()
            incoming.drop()
        }
    }
}
