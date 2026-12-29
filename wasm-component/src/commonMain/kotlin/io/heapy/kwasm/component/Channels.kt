package io.heapy.kwasm.component

import io.heapy.kwasm.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

private const val COMPLETED = 0
private const val DROPPED = 1
private const val CANCELLED = 2

internal class ChannelEnd(val owner: Activation, val wire: Wire, value: ComponentResource) : Waitable(value) {
    val readable = value !is PipeWriter
    val stream = wire.kind == Kind.STREAM
    val pipe = when (value) {
        is PipeWriter -> value.pipe
        is PipeReader -> value.pipe
        else -> null
    }
    val code = (if (stream) 2 else 4) + (if (readable) 0 else 1)
    var buffer: GuestBuffer? = null
    var copying = false
    var cancelling = false
    var done = false
    var closed = false
    var job: Job? = null
    val idle get() = !copying && !done

    // Closing a peer can post DROPPED before the first copy. A completed
    // future keeps its value even if the writer drops before delivery.
    fun validEvent(status: Int, payload: Int): Boolean {
        if (done || !stream && payload != status) return false
        if (!copying) return closed && payload == DROPPED
        return when (status) {
            DROPPED -> closed
            CANCELLED -> cancelling && !closed
            COMPLETED -> !stream || !closed && !cancelling
            else -> false
        }
    }

    fun peerDropped() {
        if (done) return
        closed = true
        notifyProgress()
    }

    fun notifyProgress() {
        val n = buffer?.progress ?: (if (stream) pending?.payload?.ushr(4) else null) ?: 0
        val status = when {
            !stream && (n == 1 || pending?.payload == COMPLETED) -> COMPLETED
            closed -> DROPPED
            cancelling -> CANCELLED
            else -> COMPLETED
        }
        pending = Event(code, index, if (stream) (n shl 4) or status else status)
        if (closed || cancelling || buffer?.remaining == 0) buffer = null
    }

    override suspend fun take(): Event {
        val event = super.take()
        val status = event.payload and 15
        done = status == DROPPED || !stream && status == COMPLETED
        cancelling = false
        copying = false
        buffer = null
        job = null
        return event
    }

    suspend fun copy(op: Builtin, address: Long, length: Int): List<Value> {
        if (!idle || set != null && !op.options.async) trap("channel busy or closed")
        val element = wire.parts.single()
        val next = GuestBuffer(CanonicalABI(CallScope(owner), op.options), element, address, length)
        copying = true
        buffer = next
        if (closed) notifyProgress()
        else if (pipe != null) pipe.match(this)
        else readHost(next)
        return completion(op.options.async)
    }

    suspend fun send(scheduler: Scheduler, consume: suspend () -> Unit, ack: (Result<Unit>) -> Unit) {
        job = scheduler.hostCall(consume) { result ->
            ack(result)
            notifyProgress()
        }
    }

    suspend fun readHost(target: GuestBuffer) {
        val source = value
        job = owner.runtime.scheduler.hostCall({
            when (source) {
                is ComponentFuture -> listOf(source.await())
                is ComponentStream -> source.read(target.chunk)
                else -> trap("invalid readable channel")
            }
        }) { result ->
            if (result.exceptionOrNull() is CancellationException && cancelling) {
                notifyProgress()
            } else {
                val elements = result.getOrThrow()
                if (elements == null) peerDropped()
                else {
                    if (elements.isEmpty() && target.length > 0) trap("stream made no progress")
                    target.write(elements)
                    notifyProgress()
                }
            }
        }
    }

    suspend fun cancel(async: Boolean): List<Value> {
        if (!copying || cancelling || syncWait || set != null && !async) trap("no cancellable copy")
        cancelling = true
        if (job != null && pending == null) {
            job?.cancel()
            owner.runtime.scheduler.collect()
        } else notifyProgress()
        return completion(async)
    }

    private suspend fun completion(async: Boolean): List<Value> {
        if (pending != null) return i32(take().payload)
        if (async) return i32(BLOCKED)
        block(owner.runtime.scheduler.thread)
    }

    suspend fun dropEnd() {
        if (copying || !readable && !stream && !done) trap("cannot drop unfinished channel")
        join(null)
        owner.handles.remove(index)
        value.drop()
    }

    override suspend fun dispose() {
        job?.cancel()
        value.drop()
    }
}

internal fun CallScope.liftChannel(t: Wire, index: Int): ComponentResource {
    val end = frame.handles[index] as? ChannelEnd ?: trap("expected readable end")
    if (!end.wire.equivalent(t) || !end.readable || !end.idle || end.set != null) trap("invalid channel transfer")
    end.pipe?.reader = null
    return take(index)
}

internal fun CallScope.lowerChannel(t: Wire, value: ComponentResource): Int {
    if (if (t.kind == Kind.FUTURE) value !is ComponentFuture else value !is ComponentStream) trap("wrong channel kind")
    val end = ChannelEnd(frame, t, value)
    val pipe = end.pipe
    if (pipe != null && (pipe.readerClosed || pipe.reader != null || !pipe.wire.equivalent(t))) {
        trap("invalid channel ownership")
    }
    val index = give(end)
    if (pipe != null) {
        pipe.reader = end
        if (pipe.writerClosed) end.peerDropped()
    }
    return index
}

internal suspend fun Activation.channel(op: Builtin, args: List<Value>): List<Value> {
    val t = checkNotNull(op.data)
    val action = (op.op - 0x0e) % 7
    if (action == 0) {
        val pipe = Pipe(runtime, t)
        val reader = if (t.kind == Kind.STREAM) StreamReader(pipe) else FutureReader(pipe)
        val input = ChannelEnd(this, t, reader)
        val output = ChannelEnd(this, t, PipeWriter(pipe))
        val readIndex = handles.add(input)
        val writeIndex = try {
            handles.add(output)
        } catch (failure: Throwable) {
            handles.remove(readIndex)
            throw failure
        }
        pipe.reader = input
        pipe.writer = output
        return listOf(Value.I64(readIndex.toLong() or (writeIndex.toLong() shl 32)))
    }
    val index = args.first().i32()
    val end = handles[index] as? ChannelEnd ?: trap("expected channel $index")
    if (end.readable != (action % 2 == 1) || !end.wire.equivalent(t)) trap("wrong channel type or direction")
    return when (action) {
        1, 2 -> {
            val count = if (end.stream) args[2].bits().canonicalCount() else 1
            val result = end.copy(op, args[1].bits(), count)
            if (end.stream && op.options.pointer == Pointer.P64) listOf(Value.I64(result.single().bits())) else result
        }
        3, 4 -> end.cancel(op.options.async)
        else -> {
            end.dropEnd()
            emptyList()
        }
    }
}
