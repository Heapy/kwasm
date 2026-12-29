package io.heapy.kwasm.component

import io.heapy.kwasm.snapshot.CheckpointWriter
import io.heapy.kwasm.GuestSuspended
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.snapshot.HostIdentity
import io.heapy.kwasm.snapshot.SnapshotLimits
import kotlinx.coroutines.Job

internal class GraphWriter(
    runtime: ComponentRuntime,
    private val out: CheckpointWriter,
    limits: SnapshotLimits,
    hooks: HostSnapshotHooks?,
) : GraphIndex(runtime, limits, hooks) {
    private val pipes = mutableListOf<Pipe>()
    private val exported = mutableSetOf<Pipe>()
    private val owners = mutableMapOf<ComponentTask, Pair<Activation, Subtask>>()
    private val jobs = mutableSetOf<Job>()

    private fun context(frame: Activation, values: LongArray) {
        if (frame.plan.contextType == ValType.I64) values.forEach(out::long)
        else values.forEach { out.int(it.toInt()) }
    }

    fun save(root: ComponentTask?, suspended: List<GuestSuspended>) = with(out) {
        val channels = linkedSetOf<Pipe>()
        for (frame in frames) {
            if (!frame.mayLeave) invalidState("incomplete canonical transfer")
            for (handle in frame.handles.slots) {
                if (handle is ChannelEnd) channels.add(handle.pipe ?: (handle.value as? ByteTransfer)?.pipe
                    ?: invalidState("host stream or future has no snapshot codec"))
                if (handle is Subtask) handle.task?.let { owners[it] = frame to handle }
            }
        }
        for (value in runtime.values) {
            for (handle in value.resources) {
                if (handle.type != null) continue
                val pipe = (handle.value as? PipeReader)?.pipe ?: invalidState("external channel in a component value")
                if (pipe.runtime !== runtime || pipe.reader != null || pipe.readerClosed ||
                    pipe.transfer != null || !exported.add(pipe)
                ) invalidState("invalid exported reader")
                channels.add(pipe)
            }
        }
        pipes.addAll(channels)
        int(pipes.size)
        pipes.forEach { pipe(it) }
        for (frame in frames) {
            int(frame.pressure)
            context(frame, frame.scratchContext)
            val table = frame.handles
            int(table.slots.size - 1)
            for (index in 1 until table.slots.size) slot(frame, table.slots[index])
            int(table.free.size)
            table.free.forEach(::int)
        }
        if (runtime.values.isNotEmpty()) {
            int(runtime.values.size)
            for (value in runtime.values) {
                val data = value.bytes
                flag(data != null)
                if (data != null) {
                    if (value.claimed) invalidState("initializer has not consumed its arguments")
                    blob(data, policy.maxTransferBytes)
                    for (handle in value.resources) {
                        if (handle.type == null) {
                            int(3)
                            int(pipes.id((handle.value as PipeReader).pipe))
                        } else slot(checkNotNull(value.origin), handle)
                    }
                }
            }
        }
        val threads = scheduler.threads
        if (root == null && (threads.isNotEmpty() || jobs.isNotEmpty() || suspended.isNotEmpty())) {
            invalidState("missing root of live component work")
        }
        val tasks = (listOfNotNull(root) + threads.map { it.task }).distinct()
        int(tasks.size)
        for (task in tasks) {
            if (task.resolved || !task.scope.settled) invalidState("component task still has live loans or returned values")
            int(frames.id(task.frame))
            int(definition(task.frame, task.def))
            flag(task.started)
            flag(task.cancelling)
            flag(task.delivered)
            if (task !== root) {
                val (caller, sub) = owners[task] ?: invalidState("missing component subtask")
                int(frames.id(caller))
                int(sub.index)
            }
        }
        int(threads.size)
        val continuations = mutableSetOf<GuestSuspended>()
        for (thread in threads) {
            int(tasks.id(thread.task))
            int(thread.index)
            flag(thread.entry != null)
            thread.entry?.let { address(runtime, it) }
            if (thread.entry?.type?.params?.single() == ValType.I64) long(thread.argument) else int(thread.argument.toInt())
            context(thread.frame, thread.context)
            flag(thread.suspended)
            flag(thread.frame.exclusive === thread)
            flag(thread.callbackYield)
            int(thread.callbackSet?.let { thread.frame.handles.slots.id(it) } ?: 0)
            val saved = thread.continuation
            if (saved != null && !continuations.add(saved)) invalidState("duplicate component continuation")
            int(saved?.let { suspended.id(it) + 1 } ?: 0)
        }
        if (suspended.size != continuations.size || scheduler.jobs != jobs.size ||
            scheduler.lifetime.children.any { it !in jobs } || scheduler.suspendedRoot !== root
        ) invalidState("unknown host continuation or incomplete component graph")
    }

    private fun pipe(pipe: Pipe) = with(out) {
        if (pipe.hasPull || (pipe.reader == null && pipe.transfer == null && !pipe.readerClosed && pipe !in exported) ||
            pipe.writer == null && !pipe.writerClosed
        ) invalidState("channel still owned by an external host")
        int(wires.id(pipe.wire))
        flag(pipe.readerClosed)
        flag(pipe.writerClosed)
        val transfer = pipe.transfer
        flag(transfer != null)
        if (transfer != null) {
            val sink = transfer.sink
            if (runtime.sinks[sink.id] !== sink || runtime.owners[HostIdentity(transfer)] !is ChannelEnd) {
                invalidState("stream sink or completion future has no registered owner")
            }
            text(sink.id, limits.maxHostParticipantIdBytes)
            flag(transfer.completed)
            text(transfer.error.orEmpty(), policy.maxStringBytes)
            blob(transfer.pending, minOf(policy.maxTransferBytes, limits.maxBlobBytes))
            int(transfer.offset)
        }
    }

    private fun slot(frame: Activation, handle: Handle?) = with(out) {
        if (handle == null) {
            int(0)
            return@with
        }
        if (handle.borrow != null || handle.lenders != 0) invalidState("cannot capture an outstanding resource loan")
        when (handle) {
            is WaitSet -> {
                int(1)
                int(handle.members.size)
                handle.members.forEach { int(it.index) }
            }
            is Subtask -> {
                int(2)
                if (!handle.abi.scope.settled || handle.cancelling && handle.state < 2) {
                    invalidState("subtask has unsettled resource transfers or cancellation")
                }
                int(definition(frame, handle.def))
                handle.values.forEach { long(it.bits()) }
                int(handle.state)
                flag(handle.delivered)
                flag(handle.cancelling)
                val operation = handle.operation
                if (operation == null && handle.state < 2 && handle.task == null) {
                    invalidState("host operation has no portable continuation")
                }
                flag(operation != null)
                if (operation != null) {
                    blob(operation.capture(), limits.maxHostParticipantStateBytes)
                    handle.job?.let { jobs.add(it) }
                }
            }
            is ChannelEnd -> {
                int(3)
                channel(frame, handle)
            }
            else -> {
                val guest = handle.value as? GuestResource
                int(if (guest == null) 5 else 4)
                val index = resources.indexOfFirst { it.second === handle.type }
                if (index < 0) invalidState("missing component resource type")
                int(index)
                if (guest != null) {
                    if (guest.dropped || guest.type !== handle.type) invalidState("stale guest resource")
                    int(guest.representation)
                } else {
                    val type = resources[index].first
                    val key = (hooks as? ComponentResourceHooks)?.externalize(type, handle.value)
                        ?: invalidState("external resource '$type' has no snapshot hook")
                    blob(key, limits.maxExternKeyBytes)
                }
            }
        }
        if (handle is Waitable) {
            val event = handle.pending
            flag(event != null)
            event?.let {
                int(it.code)
                int(it.payload)
            }
        }
    }

    private fun channel(frame: Activation, end: ChannelEnd) = with(out) {
        val transfer = end.value as? ByteTransfer
        val pipe = transfer?.pipe ?: checkNotNull(end.pipe)
        int(pipes.id(pipe))
        int(wires.id(end.wire))
        int(if (transfer != null) 2 else if (end.readable) 1 else 0)
        flag(end.copying)
        flag(end.cancelling)
        flag(end.done)
        flag(end.closed)
        val buf = end.buffer
        flag(buf != null)
        if (buf != null) {
            val op = frame.plan.steps.indexOfFirst { (_, def) -> def is Builtin && def.options === buf.abi.options }
            if (op < 0 || !buf.abi.scope.settled) invalidState("unbound guest buffer")
            int(op)
            long(buf.address)
            int(buf.length)
            int(buf.progress)
        }
        if (end.job?.isActive == true) {
            if (transfer == null && (end.readable || pipe.transfer == null)) invalidState("unbound channel job")
            jobs.add(checkNotNull(end.job))
        }
    }
}
