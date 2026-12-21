package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.WasiInput
import io.heapy.kwasm.wasi.WasiOutput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

/** Preview 2 child handles prevent drop or transfer of their parent. */
internal open class HttpParent : ComponentResource {
    private var children = 0

    fun child(): () -> Unit {
        children++
        return { children-- }
    }

    fun checkChildren() {
        if (children != 0) throw ComponentTrap("HTTP resource still has children")
    }

    override suspend fun drop() { checkChildren() }
}

internal class Incoming(val message: HttpMessage) : HttpParent() {
    private var consumed = false

    fun consume(): ComponentVariant {
        if (consumed) return err()
        consumed = true
        return ok(IncomingBody(message.takeBody()))
    }

    override suspend fun drop() {
        try { super.drop() } finally { message.drop() }
    }
}

internal class IncomingBody(val body: WasiHttpBody) : HttpParent() {
    private var opened = false
    private var moved = false

    fun open(limit: Int): ComponentVariant {
        if (opened) return err()
        opened = true
        val release = child()
        return ok(Input(body, limit) { release() })
    }

    suspend fun finish(http: WasiHttp): HttpFuture {
        checkChildren()
        moved = true
        return HttpFuture().start {
            try {
                while (body.read(65536).isNotEmpty()) { /* Drain abandoned contents before trailers. */ }
                val fields = body.trailers()?.let { HttpFields(http).loadHost(it, request = false, trailers = true) }
                ok(option(fields?.copy(frozen = true, release = child())))
            } finally { body.close() }
        }
    }

    override suspend fun drop() {
        try { super.drop() } finally { if (!moved) body.close() }
    }
}

/** A level-triggered, single-take Preview 2 future, shared by response and trailer polling. */
internal class HttpFuture : HttpParent() {
    private val signal = CompletableDeferred<Unit>()
    private var value: ComponentVariant? = null
    private var taken = false
    private lateinit var work: ComponentFuture

    suspend fun start(block: suspend HttpFuture.() -> ComponentVariant): HttpFuture = apply {
        work = componentFuture {
            try {
                value = try { block() } catch (e: Exception) { err(e.httpError()) }
                signal.complete(Unit)
            } catch (failure: Throwable) {
                signal.completeExceptionally(failure)
                throw failure
            }
        }
    }

    fun subscribe(): Pollable {
        val release = child()
        return object : Pollable {
            override val ready = signal
            override fun delay() = if (signal.isCompleted) 0uL else ULong.MAX_VALUE
            override suspend fun block() = signal.await()
            override suspend fun drop() = release()
        }
    }

    suspend fun get(): ComponentVariant {
        if (!signal.isCompleted) return option(null)
        signal.await()
        if (taken) return option(err())
        taken = true
        return option(ok(checkNotNull(value)))
    }

    override suspend fun drop() {
        try {
            work.drop()
            if (!taken) {
                val v = value?.value
                (v as? ComponentResource)?.drop()
                ((v as? ComponentVariant)?.value as? ComponentResource)?.drop()
            }
        } finally { super.drop() }
    }
}

internal class ResponseOut : ComponentResource {
    var value: ComponentVariant? = null
        private set

    fun set(status: ComponentVariant) {
        if (value != null) throw ComponentTrap("HTTP response set twice")
        value = status
    }

    override suspend fun drop() {
        if (value == null) value = err(ComponentVariant("HTTP-response-incomplete"))
    }
}

internal class Outgoing(
    private val http: WasiHttp,
    val headers: HttpFields,
    private val request: Boolean,
) : HttpParent() {
    val head = HttpHead()
    private var body: OutgoingBody? = null
    private var moved = false

    fun body(): ComponentVariant {
        if (body != null) return err()
        val out = OutgoingBody(http, headers, request)
        body = out
        return ok(out)
    }

    fun move(options: HttpOptions? = null): HttpMessage {
        checkChildren()
        if (moved) throw ComponentTrap("HTTP message already consumed")
        moved = true
        return HttpMessage(http, headers, request, body?.reader() ?: WasiHttpBody(), options, head)
    }

    override suspend fun drop() {
        try { super.drop() } finally { if (!moved) body?.abandon() }
    }
}

/** Preview 2 permits submitting headers before finishing the body. Coalesce tiny writes. */
internal class OutgoingBody(
    private val http: WasiHttp,
    private val headers: HttpFields,
    private val request: Boolean,
) : HttpParent(), WasiOutput, WasiInput {
    private class Chunk {
        val bytes = ByteArray(8192)
        var used = 0
        var position = 0
    }

    private val queue = ArrayDeque<Chunk>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private var total = 0
    private var opened = false
    private var complete = false
    private var failure: ComponentVariant? = null
    private var trailers: WasiHttpFields? = null

    fun open(limit: Int): ComponentVariant {
        if (opened) return err()
        opened = true
        val release = child()
        return ok(Output(this, limit) { release() })
    }

    override suspend fun write(bytes: ByteArray): Int {
        if (complete) httpFailure("connection-terminated")
        if (bytes.size > http.maxBodyBytes - total) {
            val kind = if (request) "HTTP-request-body-size" else "HTTP-response-body-size"
            fail(ComponentVariant(kind, option(http.maxBodyBytes.toLong())))
            throw WasiHttpException(checkNotNull(failure))
        }
        total += bytes.size
        var off = 0
        while (off < bytes.size) {
            val chunk = queue.lastOrNull()?.takeIf { it.used < it.bytes.size } ?: Chunk().also(queue::addLast)
            val n = minOf(chunk.bytes.size - chunk.used, bytes.size - off)
            bytes.copyInto(chunk.bytes, chunk.used, off, off + n)
            off += n
            chunk.used += n
        }
        changed.trySend(Unit)
        return bytes.size
    }

    override suspend fun read(maximumBytes: Int): ByteArray {
        while (queue.isEmpty() && !complete) changed.receiveCatching()
        failure?.let { throw WasiHttpException(it) }
        val chunk = queue.firstOrNull() ?: return ByteArray(0)
        val start = chunk.position
        chunk.position += minOf(chunk.used - start, maximumBytes)
        if (chunk.position == chunk.used) queue.removeFirst()
        return chunk.bytes.copyOfRange(start, chunk.position)
    }

    fun reader() = WasiHttpBody(this, { trailers }, { abandon() })

    fun finish(fields: HttpFields?): ComponentVariant {
        checkChildren()
        failure?.let { return err(it) }
        val length = try { headers.contentLength() } catch (e: WasiHttpException) { return fail(e.error) }
        if (length != null && length != total.toLong()) {
            return fail(ComponentVariant(if (request) "HTTP-request-body-size" else "HTTP-response-body-size", option(total.toLong())))
        }
        trailers = fields?.list()
        complete = true
        changed.close()
        return ok()
    }

    private fun fail(error: ComponentVariant): ComponentVariant {
        failure = error
        complete = true
        queue.clear()
        changed.close()
        return err(error)
    }

    fun abandon() {
        if (!complete) fail(ComponentVariant("connection-terminated"))
        queue.clear()
    }

    override suspend fun drop() {
        try { super.drop() } finally { if (!complete) abandon() }
    }
}
