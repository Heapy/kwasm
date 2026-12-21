package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.WasiInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

internal fun ComponentVariant.unwrapHttp(): Any? =
    if (case == "err") throw WasiHttpException(value as ComponentVariant) else value

/** Adapt a guest's owned ends. Neither contents nor trailers are copied ahead of demand. */
internal fun guestBody(stream: ComponentStream?, trailers: ComponentFuture) = WasiHttpBody(
    source = WasiInput { maximum ->
        val data = stream?.read(maximum)
        if (data != null && data.size !in 1..maximum) throw ComponentTrap("invalid HTTP body chunk")
        data?.bytes() ?: ByteArray(0)
    },
    finish = {
        val fields = ((trailers.await() as ComponentVariant).unwrapHttp() as ComponentVariant).value
        if (fields is HttpFields) try { fields.list() } finally { fields.drop() } else null
    },
    release = {
        try { stream?.drop() } finally { trailers.drop() }
    },
)

internal class HttpMessage(
    private val http: WasiHttp,
    val headers: HttpFields,
    private val request: Boolean,
    private val source: WasiHttpBody,
    val timeouts: HttpOptions? = null,
    val head: HttpHead = HttpHead(),
) : ComponentResource {
    private val sent = CompletableDeferred<ComponentVariant>()
    private var moved = false

    fun pair(): List<Any?> = listOf(this, object : ComponentFuture {
        override suspend fun await(): Any? = sent.await()
    })

    override suspend fun drop() {
        if (!moved) {
            moved = true
            sent.complete(err(ComponentVariant("connection-terminated")))
            source.close()
        }
    }

    private fun sizeError(): Nothing = httpFailure(
        if (request) "HTTP-request-body-size" else "HTTP-response-body-size", option(http.maxBodyBytes.toLong()),
    )

    fun takeBody(delivered: CompletableDeferred<Unit>? = null): WasiHttpBody {
        if (moved) throw ComponentTrap("HTTP message already consumed")
        val expected = headers.contentLength()
        if (expected != null && expected > http.maxBodyBytes) sizeError()
        moved = true
        var total = 0L
        var final = false
        fun fail(e: Throwable): Nothing {
            if (e !is CancellationException && e !is ComponentTrap) sent.complete(err(e.httpError()))
            throw e
        }
        return WasiHttpBody(
            source = WasiInput { limit ->
                try {
                    val bytes = source.read(minOf(limit.toLong(), http.maxBodyBytes - total + 1).toInt())
                    total += bytes.size
                    if (total > http.maxBodyBytes) sizeError()
                    if (expected != null && (total > expected || bytes.isEmpty() && total != expected)) {
                        httpFailure(if (request) "HTTP-protocol-error" else "HTTP-response-incomplete")
                    }
                    bytes
                } catch (e: Exception) { fail(e) }
            },
            finish = {
                try {
                    val trailers = source.trailers()?.let { HttpFields(http).loadHost(it, request, trailers = true).list() }
                    final = true
                    if (delivered == null) sent.complete(ok()) else delivered.complete(Unit)
                    trailers
                } catch (e: Exception) { fail(e) }
            },
            release = {
                if (!final) {
                    sent.complete(err(ComponentVariant("connection-terminated")))
                    delivered?.complete(Unit)
                }
                source.close()
            },
        )
    }

    /** The receiver reports its result independently. Awaiting it before EOF could deadlock both peers. */
    suspend fun consumeBody(receiver: ComponentFuture): List<Any?> {
        val ended = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Unit>()
        var error: ComponentVariant? = null
        val body = try {
            takeBody(delivered)
        } catch (failure: WasiHttpException) {
            error = failure.error
            sent.complete(err(failure.error))
            delivered.complete(Unit)
            drop()
            WasiHttpBody()
        }
        componentFuture {
            try {
                val status = receiver.await() as ComponentVariant
                if (status.case == "ok") delivered.await()
                sent.complete(status)
            } finally { receiver.drop() }
        }
        val stream = object : ComponentStream {
            override suspend fun read(maxElements: Int): List<Any?>? {
                if (ended.isCompleted) return null
                if (maxElements == 0) return emptyList()
                try {
                    val bytes = body.read(maxElements)
                    if (bytes.isNotEmpty()) return bytes.elements()
                } catch (e: Exception) {
                    error = e.httpError()
                }
                ended.complete(Unit)
                return null
            }
            override suspend fun drop() {
                if (ended.complete(Unit)) {
                    error = ComponentVariant("connection-terminated")
                    body.close()
                }
            }
        }
        val trailers = object : ComponentFuture {
            private var dropped = false
            override suspend fun await(): Any? {
                ended.await()
                error?.let { return err(it) }
                return try {
                    ok(option(body.trailers()?.let { HttpFields(http).loadHost(it, request, trailers = true).copy(true) }))
                } catch (e: Exception) { err(e.httpError()) }
            }
            override suspend fun drop() {
                if (dropped) return
                dropped = true
                if (ended.isCompleted) body.close() else componentFuture {
                    try { ended.await() } finally { body.close() }
                }
            }
        }
        return listOf(stream, trailers)
    }

    fun request(): WasiHttpRequest {
        head.checkTarget()
        return WasiHttpRequest(head.method, head.path, head.scheme, head.authority, headers.list(), takeBody(), timeouts?.values)
    }

    fun response(): WasiHttpResponse = WasiHttpResponse(head.status, headers.list(), takeBody())
}

internal fun WasiHttp.incoming(req: WasiHttpRequest): HttpMessage {
    val head = HttpHead().also { it.load(req) }
    val fields = HttpFields(this).loadHost(req.headers, request = true)
    return HttpMessage(this, fields, true, req.body, req.options?.let(::HttpOptions), head)
}

internal fun WasiHttp.reply(response: WasiHttpResponse): HttpMessage {
    val head = HttpHead()
    if (head.assignStatus(response.status).case != "ok") httpFailure("HTTP-protocol-error")
    val fields = HttpFields(this).loadHost(response.headers, request = false)
    return HttpMessage(this, fields, false, response.body, head = head)
}

internal suspend fun WasiHttp.dispatch(message: HttpMessage, handler: WasiHttpHandler?): ComponentVariant {
    try {
        if (handler == null) httpFailure("HTTP-request-denied")
        val req = message.request()
        val response = try {
            handler.handle(req)
        } catch (failure: Throwable) {
            req.body.close()
            throw failure
        }
        try {
            if (response.body !== req.body) req.body.close()
            return ok(reply(response))
        } catch (failure: Throwable) {
            response.body.close()
            throw failure
        }
    } catch (e: Exception) {
        return err(e.httpError())
    } finally {
        message.drop()
    }
}
