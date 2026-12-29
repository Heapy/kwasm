package io.heapy.kwasm.component

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext

/** A guest retains the buffer until its event is taken. Only matched elements are lifted. */
internal class GuestBuffer(
    val abi: CanonicalABI,
    val type: Wire,
    val address: Long,
    val length: Int,
) {
    var progress = 0
    val remaining get() = length - progress
    private val layout = type.layout(abi.options.pointer)
    private val stride = layout.size
    private val limit = abi.frame.runtime.limits
    private val maximum = minOf(limit.maxChunkElements, limit.maxElements, limit.maxTransferBytes / maxOf(1, stride))
    val chunk get() = minOf(remaining, maximum)

    init {
        if (length !in 0 until (1 shl 28)) trap("invalid stream length")
        if (length != 0 && maximum == 0) trap("stream element exceeds transfer limit")
        if (type.kind != Kind.UNIT) {
            if (address % layout.alignment != 0L) trap("misaligned stream buffer")
            abi.storage.memory.checkRange(address, length.toLong() * stride)
        }
    }

    private fun position(): Long = address + progress.toLong() * stride

    fun readBytes(n: Int): ByteArray {
        if (type.kind != Kind.U8 || n !in 0..chunk) trap("invalid byte stream read")
        return abi.storage.memory.load(position(), n).also { progress += n }
    }

    suspend fun read(n: Int): List<Any?> {
        if (type.kind == Kind.U8) return ByteElements(readBytes(n))
        if (n !in 0..chunk) trap("invalid stream read length")
        return abi.scope.use {
            val result = List(n) {
                val value = if (type.kind == Kind.UNIT) Unit else abi.load(type, position())
                progress++
                value
            }
            result
        }
    }

    suspend fun write(values: List<Any?>) {
        if (values.size > chunk) trap("stream producer exceeded buffer bound")
        if (type.kind == Kind.U8 && values is ByteElements) {
            abi.storage.memory.store(position(), values.bytes)
            progress += values.size
            return
        }
        abi.scope.use {
            abi.frame.guarded {
                for (value in values) {
                    if (type.kind != Kind.UNIT) abi.store(type, value, position())
                    progress++
                }
            }
        }
    }
}

/**
 * Rendezvous between the two ends of a guest channel. No write is buffered
 * speculatively. A host reader asks the owner to lift at most one bounded chunk.
 */
internal class Pipe(val runtime: ComponentRuntime, val wire: Wire) {
    var reader: ChannelEnd? = null
    var writer: ChannelEnd? = null
    var readerClosed = false
    var writerClosed = false
    var transfer: ByteTransfer? = null
    val hasPull get() = pull != null
    private class Pull(val maximum: Int, val sink: (suspend (List<Any?>) -> Unit)?) {
        val delivery = CompletableDeferred<List<Any?>?>()
    }
    private var pull: Pull? = null

    suspend fun match(start: ChannelEnd?) {
        val output = writer ?: return
        val source = output.buffer ?: return
        transfer?.let { return it.start(output, source) }
        val input = reader
        val host = pull
        if (host != null) {
            if (source.remaining == 0) {
                output.notifyProgress()
                return
            }
            val elements = source.read(minOf(source.chunk, host.maximum))
            pull = null
            val sink = host.sink
            if (sink == null) {
                host.delivery.complete(elements)
                output.notifyProgress()
            } else {
                // In particular, stat() following a completed file write must
                // observe that write even before the status future is awaited.
                output.send(runtime.scheduler, { sink(elements) }) { result ->
                    result.fold(
                        onSuccess = { host.delivery.complete(elements) },
                        onFailure = { host.delivery.completeExceptionally(it) },
                    )
                }
            }
            return
        }
        if (input == null || input.buffer == null) return
        val target = checkNotNull(input.buffer)
        val type = wire.parts.single().kind
        if (output.owner === input.owner && type !in Kind.S8..Kind.F64 && type != Kind.UNIT) {
            trap("non-numeric channel transfer within a component")
        }
        if (source.remaining > 0 && target.remaining > 0) {
            val count = minOf(source.chunk, target.chunk)
            target.write(source.read(count))
            input.notifyProgress()
            output.notifyProgress()
        } else if (source.remaining == 0) {
            // With two zero-length buffers the write receives the readiness signal.
            output.notifyProgress()
        } else {
            input.notifyProgress()
        }
        if (start?.pending != null) start.buffer = null
    }

    suspend fun receive(maximum: Int, sink: (suspend (List<Any?>) -> Unit)? = null): List<Any?>? {
        if (maximum <= 0) trap("expected positive host read bound")
        if (readerClosed) trap("read after drop")
        if (writerClosed) return null
        if (reader != null || pull != null) trap("concurrent channel read")
        val request = Pull(maximum, sink)
        pull = request
        try {
            if (currentCoroutineContext()[ComponentContext]?.scheduler === runtime.scheduler) {
                runtime.scheduler.post { if (pull === request) match(null) }
            } else {
                runtime.execute {
                    match(null)
                    runtime.scheduler.drive { request.delivery.isCompleted }
                }
            }
            return request.delivery.await()
        } finally {
            if (pull === request) pull = null
        }
    }

    fun closeReader() {
        reader = null
        readerClosed = true
        pull?.delivery?.complete(null)
        pull = null
        writer?.peerDropped()
    }

    fun closeWriter() {
        writer = null
        writerClosed = true
        transfer?.finish()
        pull?.delivery?.complete(null)
        pull = null
        reader?.peerDropped()
    }
}

internal sealed class PipeReader(val pipe: Pipe) : ComponentResource {
    override suspend fun drop() { pipe.closeReader() }
}

internal class StreamReader(pipe: Pipe) : PipeReader(pipe), ComponentStream {
    override suspend fun read(maxElements: Int): List<Any?>? = pipe.receive(maxElements)
    override suspend fun consume(maxElements: Int, sink: suspend (List<Any?>) -> Unit) {
        while (pipe.receive(maxElements, sink) != null) {
            // Request the next chunk only after committing the previous one.
        }
    }
}

internal class FutureReader(pipe: Pipe) : PipeReader(pipe), ComponentFuture {
    private var consumed = false
    override suspend fun await(): Any? {
        if (consumed) trap("future already consumed")
        val result = pipe.receive(1) ?: trap("future closed without a value")
        consumed = true
        return result.single()
    }
}

internal class PipeWriter(val pipe: Pipe) : ComponentResource {
    override suspend fun drop() { pipe.closeWriter() }
}
