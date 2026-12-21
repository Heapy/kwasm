package io.heapy.kwasm.component

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.HostSnapshotHooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** Host state for a suspended import. Resume must continue after the last committed effect. */
@ExperimentalKwasmApi
public interface ComponentOperation {
    public fun capture(): ByteArray
    public suspend fun resume(): Any?
}

@ExperimentalKwasmApi
public interface ResumableComponentFunction : ComponentFunction {
    public fun begin(arguments: List<Any?>): ComponentOperation
    public fun restore(payload: ByteArray): ComponentOperation
    override suspend fun call(arguments: List<Any?>): Any? = begin(arguments).resume()
}

/** Restore must authorize the key and return an independently owned resource. */
@ExperimentalKwasmApi
public interface ComponentResourceHooks : HostSnapshotHooks {
    public fun externalize(type: String, resource: ComponentResource): ByteArray?
    public fun rehydrate(type: String, key: ByteArray): ComponentResource?
}

/** A prefix returned by write is durable. A suspended write has not committed any part of its input. */
@ExperimentalKwasmApi
public interface ComponentByteSink {
    public val id: String
    public val maximum: Int
    public suspend fun write(bytes: ByteArray): Int
    public fun failure(error: Exception): String
}

/** Use the scheduler's acknowledged byte transfer when the stream originates in the guest. */
@ExperimentalKwasmApi
public suspend fun ComponentStream.transferTo(sink: ComponentByteSink): ComponentFuture? {
    if (this !is StreamReader) return null
    if (pipe.wire.parts.single().kind != Kind.U8 || pipe.reader != null || pipe.transfer != null || pipe.readerClosed) {
        trap("invalid byte stream ownership")
    }
    val transfer = ByteTransfer(pipe, sink)
    pipe.transfer = transfer
    if (pipe.writerClosed) transfer.finish()
    else if (sink.maximum <= 0) transfer.finish("io")
    else pipe.match(null)
    return transfer
}

internal class ByteTransfer(val pipe: Pipe, val sink: ComponentByteSink) : ComponentFuture {
    private val completion = CompletableDeferred<ComponentVariant>()
    var pending = ByteArray(0)
    var offset = 0
    var error: String? = null
    val completed get() = completion.isCompleted

    fun finish(failure: String? = null) {
        if (completed) return
        error = failure
        completion.complete(if (failure == null) ComponentVariant("ok") else ComponentVariant("err", failure))
        pipe.closeReader()
    }

    override suspend fun await(): ComponentVariant = completion.await()

    override suspend fun drop() {
        if (completed) return
        pipe.writer?.job?.cancel()
        completion.cancel()
        pipe.closeReader()
    }

    suspend fun start(output: ChannelEnd, source: GuestBuffer) {
        if (pending.isNotEmpty()) trap("concurrent byte stream write")
        if (source.remaining == 0) {
            output.notifyProgress()
            return
        }
        val values = source.read(minOf(source.chunk, sink.maximum))
        pending = ByteArray(values.size) { (values[it] as Int).toByte() }
        resume(output)
    }

    suspend fun resume(output: ChannelEnd) {
        output.send(pipe.runtime.scheduler, {
            var step = pending.size
            while (offset < pending.size) {
                val size = minOf(step, pending.size - offset)
                val count = sink.write(pending.copyOfRange(offset, offset + size))
                if (count !in 1..size) trap("invalid byte sink progress")
                offset += count
                step = count
            }
        }) { result ->
            val failure = result.exceptionOrNull()
            if (failure != null) {
                when (failure) {
                    is CancellationException -> if (!completed) finish("io")
                    is ComponentTrap -> throw failure
                    is Exception -> finish(sink.failure(failure))
                    else -> throw failure
                }
            }
            pending = ByteArray(0)
            offset = 0
        }
    }
}
