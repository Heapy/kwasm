package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.*

internal class IoFailure(val cause: Throwable) : ComponentResource

internal abstract class IoStream(val limit: Int, private val release: suspend () -> Unit) : ComponentResource {
    var closed: Boolean = false
    private var children = 0
    protected abstract val pending: Job?
    protected open suspend fun prepare(): Job? = pending

    suspend fun stop() {
        closed = true
        pending?.cancelAndJoin()
    }

    fun subscribe(): Pollable {
        children++
        return object : Pollable {
            override suspend fun signal() = if (closed) null else prepare()
            override suspend fun drop() { children-- }
        }
    }

    override suspend fun drop() {
        try {
            if (children != 0) throw ComponentTrap("stream still has pollables")
        } finally {
            withContext(NonCancellable) {
                try { stop() } finally { release() }
            }
        }
    }

    suspend inline fun io(block: () -> Any): ComponentVariant {
        if (closed) return err(ComponentVariant("closed"))
        return try {
            ok(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (trap: ComponentTrap) {
            throw trap
        } catch (failure: Exception) {
            closed = true
            err(ComponentVariant("last-operation-failed", IoFailure(failure)))
        }
    }
}

internal class Input(
    private val source: WasiInput,
    limit: Int,
    release: suspend () -> Unit = {},
) : IoStream(limit, release) {
    override var pending: Deferred<Result<ByteArray>>? = null
        private set
    private var offset = 0

    private suspend fun fetch(maximum: Int): ByteArray {
        if (maximum == 0) throw WasiFileSystemException(WasiErrno.TOOBIG)
        return source.read(maximum).also {
            if (it.size > maximum) throw ComponentTrap("input exceeded read limit")
        }
    }

    // One bounded read is shared by every subscription until its bytes have been consumed.
    private suspend fun start(maximum: Int): Deferred<Result<ByteArray>> =
        pending ?: componentAsync { runCatching { fetch(maximum) } }.also { pending = it }

    override suspend fun prepare() = start(minOf(limit, 4096))

    suspend fun read(n: Long, skip: Boolean = false, blocking: Boolean = false): ComponentVariant = io {
        if (n == 0L && pending?.isCompleted != true) return@io if (skip) 0L else byteArrayOf()
        val maximum = minOf(n.toULong(), limit.toULong(), 65536uL).toInt()
        val bytes = if (blocking && pending == null) fetch(maximum) else {
            val read = start(maximum)
            if (!blocking && !read.isCompleted) return@io if (skip) 0L else byteArrayOf()
            read.await().getOrThrow()
        }
        if (bytes.isEmpty()) {
            closed = true
            return err(ComponentVariant("closed"))
        }
        val count = minOf(bytes.size - offset, maximum)
        val data = when {
            skip -> count.toLong()
            count == bytes.size -> bytes
            else -> bytes.copyOfRange(offset, offset + count)
        }
        offset += count
        if (offset == bytes.size) {
            offset = 0
            pending = null
        }
        data
    }
}

internal class Output(
    private val sink: WasiOutput,
    limit: Int,
    release: suspend () -> Unit = {},
) : IoStream(limit, release) {
    override var pending: Deferred<Result<Unit>>? = null
        private set
    private var permit = 0

    private suspend fun drain(blocking: Boolean) {
        val write = pending ?: return
        if (blocking || write.isCompleted) {
            write.await().getOrThrow()
            pending = null
        }
    }

    suspend fun checkWrite() = io {
        drain(false)
        if (limit == 0) throw WasiFileSystemException(WasiErrno.TOOBIG)
        permit = if (pending == null) minOf(limit, 65536) else 0
        permit.toLong()
    }

    suspend fun write(bytes: ByteArray, blocking: Boolean) = io {
        if (bytes.size > limit || (!blocking && bytes.size > permit)) throw ComponentTrap("write exceeds permit")
        permit = 0
        drain(blocking)
        if (blocking) sink.writeAll(bytes)
        else if (bytes.isNotEmpty()) {
            pending = componentAsync { runCatching { sink.writeAll(bytes) } }
            drain(false)
        }
    }

    suspend fun flush(blocking: Boolean) = io {
        permit = 0
        drain(blocking)
    }

    suspend fun zeros(length: Long, blocking: Boolean): ComponentVariant {
        if (length !in 0..limit.toLong() || !blocking && length > permit) {
            throw ComponentTrap("zero write exceeds transfer limit")
        }
        return write(ByteArray(length.toInt()), blocking)
    }

    suspend fun splice(input: Input, length: Long, blocking: Boolean): ComponentVariant {
        if (blocking) {
            val flush = flush(true)
            if (flush.case != "ok") return flush
        }
        val allowed = checkWrite()
        if (allowed.case != "ok") return allowed
        val count = minOf(length.toULong(), (allowed.value as Long).toULong()).toLong()
        val result = input.read(count, blocking = blocking)
        if (result.case != "ok") return result
        val bytes = result.value as ByteArray
        val written = write(bytes, blocking = false)
        return if (written.case == "ok") ok(bytes.size.toLong()) else written
    }
}

internal suspend fun WasiOutput.writeAll(bytes: ByteArray) {
    var offset = 0
    var step = bytes.size
    while (offset < bytes.size) {
        val count = minOf(step, bytes.size - offset)
        val n = write(if (offset == 0) bytes else bytes.copyOfRange(offset, offset + count))
        if (n !in 1..count) throw WasiFileSystemException(WasiErrno.IO)
        if (n < count) step = n
        offset += n
    }
}

internal fun Host.preview2Streams(b: WasiBindings) {
    P2IoError(b).errorToDebugString { (it as IoFailure).cause.toString() }
    P2IoStreams(b).apply {
        inputStreamSubscribe { (it as Input).subscribe() }
        inputStreamRead { input, n -> (input as Input).read(n) }
        inputStreamBlockingRead { input, n -> (input as Input).read(n, blocking = true) }
        inputStreamSkip { input, n -> (input as Input).read(n, skip = true) }
        inputStreamBlockingSkip { input, n -> (input as Input).read(n, skip = true, blocking = true) }
        outputStreamSubscribe { (it as Output).subscribe() }
        outputStreamCheckWrite { (it as Output).checkWrite() }
        outputStreamWrite { output, data -> (output as Output).write(data, false) }
        outputStreamBlockingWriteAndFlush { output, data -> (output as Output).write(data, true) }
        outputStreamFlush { (it as Output).flush(false) }
        outputStreamBlockingFlush { (it as Output).flush(true) }
        outputStreamWriteZeroes { output, n -> (output as Output).zeros(n, false) }
        outputStreamBlockingWriteZeroesAndFlush { output, n -> (output as Output).zeros(n, true) }
        outputStreamSplice { output, input, n -> (output as Output).splice(input as Input, n, false) }
        outputStreamBlockingSplice { output, input, n -> (output as Output).splice(input as Input, n, true) }
    }
}
