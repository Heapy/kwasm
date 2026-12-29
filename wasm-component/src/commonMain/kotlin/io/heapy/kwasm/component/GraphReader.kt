package io.heapy.kwasm.component

import io.heapy.kwasm.snapshot.CheckpointReader
import io.heapy.kwasm.GuestSuspended
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.snapshot.HostIdentity
import io.heapy.kwasm.snapshot.SnapshotLimits

internal class GraphReader(
    runtime: ComponentRuntime,
    private val source: CheckpointReader,
    limits: SnapshotLimits,
    hooks: HostSnapshotHooks?,
    private val acquired: MutableList<ComponentResource>,
) : GraphIndex(runtime, limits, hooks) {
    private val pipes = mutableListOf<Pipe>()
    private val exported = mutableSetOf<Pipe>()
    private val outstanding = mutableSetOf<Subtask>()

    private fun context(frame: Activation, values: LongArray) {
        val wide = frame.plan.contextType == ValType.I64
        for (i in values.indices) values[i] = if (wide) source.long() else source.int().address()
    }

    fun load(active: Boolean, stacks: List<GuestSuspended>) = with(source) {
        repeat(count(policy.maxHandles, 16)) { pipes.add(pipe()) }
        for (frame in frames) {
            frame.pressure = index(65536)
            context(frame, frame.scratchContext)
            val table = frame.handles
            val joins = mutableListOf<Pair<WaitSet, List<Int>>>()
            val n = count(policy.maxHandles)
            repeat(n) { table.slots.add(null) }
            val unused = mutableSetOf<Int>()
            for (id in 1..n) {
                val handle = slot(frame, id, joins)
                if (handle == null) unused.add(id) else table.restore(id, handle)
            }
            expect(unused.size)
            repeat(unused.size) {
                val id = int()
                if (!unused.remove(id)) malformedState("invalid free handle list")
                table.free.addLast(id)
            }
            for ((set, members) in joins) {
                for (id in members) {
                    val member = handle(frame, id) as? Waitable ?: malformedState("invalid waitable")
                    if (member.set != null) malformedState("duplicate wait set member")
                    member.join(set)
                }
            }
        }
        if (runtime.values.isNotEmpty()) {
            expect(runtime.values.size)
            for (value in runtime.values) {
                value.bytes = null
                if (flag()) value.restore(blob(policy.maxTransferBytes)) { wire ->
                    val kind = index(6)
                    if (kind == 3) {
                        val pipe = pipes[index(pipes.size)]
                        if (!wire.equivalent(pipe.wire) || pipe.reader != null || pipe.readerClosed ||
                            pipe.transfer != null || !exported.add(pipe)
                        ) malformedState("invalid exported reader")
                        if (wire.kind == Kind.STREAM) StreamReader(pipe) else FutureReader(pipe)
                    } else {
                        val expected = wire.resource?.let { value.origin?.resource(it) }
                            ?: malformedState("invalid handle in exported value")
                        if (kind !in 4..5) malformedState("invalid exported resource")
                        val handle = resource(kind)
                        if (handle.type !== expected) malformedState("exported resource type mismatch")
                        handle.value
                    }
                }
            }
        }
        checkPipes(active)
        val tasks = List(count(policy.maxTasks, 20)) { task(it == 0) }
        if (active != tasks.isNotEmpty() || outstanding.isNotEmpty()) malformedState("incomplete component task graph")
        scheduler.restored = tasks.firstOrNull()
        val pending = stacks.toMutableSet()
        repeat(count(policy.maxTasks, 36)) {
            val thread = thread(tasks, stacks)
            thread.continuation?.let {
                if (!pending.remove(it)) malformedState("duplicate suspended stack")
            }
            if (!scheduler.add(thread)) malformedState("too many restored threads")
        }
        if (pending.isNotEmpty() || tasks.any { task -> scheduler.threads.none { it.task === task } }) {
            malformedState("unattached component thread or Core stack")
        }
    }

    private fun pipe(): Pipe = with(source) {
        val wire = wires[index(wires.size)]
        val result = Pipe(runtime, wire)
        result.readerClosed = flag()
        result.writerClosed = flag()
        if (flag()) {
            if (wire.kind != Kind.STREAM || wire.parts.single().kind != Kind.U8) malformedState("invalid byte pipe")
            val sink = runtime.sinks[text(limits.maxHostParticipantIdBytes)] ?: invalidState("missing byte sink")
            val transfer = ByteTransfer(result, sink)
            result.transfer = transfer
            val done = flag()
            val error = text(policy.maxStringBytes)
            transfer.pending = blob(minOf(policy.maxTransferBytes, limits.maxBlobBytes, sink.maximum.coerceAtLeast(0)))
            transfer.offset = int()
            if (done != result.readerClosed || done && transfer.pending.isNotEmpty() ||
                !done && (error != "" || result.writerClosed) ||
                transfer.offset !in 0..(transfer.pending.size - 1).coerceAtLeast(0)
            ) malformedState("invalid byte transfer progress")
            if (done) transfer.finish(error.ifEmpty { null })
        }
        result
    }

    private fun checkPipes(active: Boolean) {
        for (pipe in pipes) {
            if ((pipe.writer == null) != pipe.writerClosed ||
                (pipe.reader == null) != (pipe.readerClosed || pipe.transfer != null || pipe in exported)
            ) malformedState("incomplete channel graph")
            val transfer = pipe.transfer ?: continue
            if (runtime.owners[HostIdentity(transfer)] !is ChannelEnd) malformedState("missing transfer future")
            if (transfer.pending.isNotEmpty()) {
                val writer = pipe.writer ?: malformedState("no writer for pending transfer")
                val progress = writer.buffer?.progress
                if (!active || progress != transfer.pending.size || writer.pending != null || writer.cancelling) {
                    malformedState("inconsistent byte transfer and guest write")
                }
            }
        }
    }

    private fun slot(frame: Activation, id: Int, joins: MutableList<Pair<WaitSet, List<Int>>>): Handle? = with(source) {
        val kind = index(6)
        val result = when (kind) {
            0 -> return@with null
            1 -> WaitSet().also { joins.add(it to List(count(policy.maxHandles)) { int() }) }
            2 -> subtask(frame)
            3 -> channel(frame)
            else -> resource(kind)
        }
        if (result is Waitable && flag()) {
            val event = Event(int(), id, int())
            when (result) {
                is ChannelEnd -> {
                    val status = event.payload and 15
                    if (event.code != result.code || !result.validEvent(status, event.payload)) {
                        malformedState("invalid channel event")
                    }
                }
                is Subtask -> if (event.code != 1 || event.payload != result.state || result.delivered) {
                    malformedState("invalid subtask event")
                }
            }
            result.pending = event
        }
        if (result is ChannelEnd && result.pending == null &&
            (result.copying && result.buffer == null || result.closed && !result.done)
        ) malformedState("incomplete channel operation")
        return@with result
    }

    private fun resource(kind: Int): Handle = with(source) {
        val (name, type) = resources[index(resources.size)]
        if ((kind == 4) != (type.origin != null)) malformedState("wrong resource owner")
        val value = if (kind == 4) GuestResource(type, int()) else {
            val key = blob(limits.maxExternKeyBytes)
            val value = (hooks as? ComponentResourceHooks)?.rehydrate(name, key)
                ?: invalidState("external resource '$name' was not authorized")
            if (HostIdentity(value) in runtime.owners) invalidState("resource hook returned an existing owner")
            acquired.add(value)
            value
        }
        Handle(value, type)
    }

    private fun subtask(frame: Activation): Subtask = with(source) {
        val (ref, def) = frame.plan.steps[index(frame.plan.steps.size)]
        if (def !is Lower || !def.options.async) malformedState("invalid subtask binding")
        val values = ref.funcType.params.map { it.value(long()) }
        val sub = Subtask(CanonicalABI(CallScope(frame), def.options), def, values)
        sub.state = index(5)
        sub.delivered = flag()
        sub.cancelling = flag()
        if ((sub.delivered || sub.cancelling) && sub.state < 2) malformedState("invalid subtask progress")
        if (flag()) {
            if (sub.state != 1) malformedState("invalid host operation phase")
            val callee = frame[def.function] as? ResumableComponentFunction
                ?: invalidState("missing operation restore hook")
            sub.operation = callee.restore(blob(limits.maxHostParticipantStateBytes))
        } else if (sub.state < 2) outstanding.add(sub)
        sub
    }

    private fun channel(frame: Activation): ChannelEnd = with(source) {
        val pipe = pipes[index(pipes.size)]
        val type = wires[index(wires.size)]
        val kind = index(3)
        if (kind < 2 && !type.equivalent(pipe.wire)) malformedState("unmatched pipe type")
        val value = when (kind) {
            0 -> PipeWriter(pipe)
            1 -> if (type.kind == Kind.STREAM) StreamReader(pipe) else FutureReader(pipe)
            else -> pipe.transfer?.takeIf { type.kind == Kind.FUTURE } ?: malformedState("missing stream transfer")
        }
        val end = ChannelEnd(frame, type, value)
        when (kind) {
            0 -> {
                if (pipe.writer != null) malformedState("duplicate channel writer")
                pipe.writer = end
            }
            1 -> {
                if (pipe.reader != null) malformedState("duplicate channel reader")
                pipe.reader = end
            }
        }
        end.copying = flag()
        end.cancelling = flag()
        end.done = flag()
        end.closed = flag()
        if (end.copying && end.done || !end.copying && end.cancelling) malformedState("invalid channel state")
        if (flag()) {
            val op = frame.plan.steps[index(frame.plan.steps.size)].second as? Builtin
                ?: malformedState("invalid channel buffer binding")
            val expected = (if (end.stream) 0x0e else 0x15) + if (end.readable) 1 else 2
            if (!end.copying || op.op != expected || op.data?.equivalent(type) != true) {
                malformedState("invalid channel copy")
            }
            val address = long()
            val length = int()
            if (op.options.pointer.unpack(address) != address || !end.stream && length != 1) {
                malformedState("invalid guest buffer")
            }
            val buf = GuestBuffer(CanonicalABI(CallScope(frame), op.options), type.parts.single(), address, length)
            buf.progress = index(length + 1)
            end.buffer = buf
        }
        end
    }

    private fun task(root: Boolean): ComponentTask = with(source) {
        val frame = frames[index(frames.size)]
        val (ref, def) = frame.plan.steps[index(frame.plan.steps.size)]
        if (def !is Lift) malformedState("invalid task entry")
        val entry = frame[ref] as Lifted
        val started = flag()
        val cancelling = flag()
        val delivered = flag()
        if (!cancelling && delivered || !started && root) malformedState("invalid task state")
        val task = if (root) ComponentTask(entry, { invalidState("root arguments already consumed") }) {} else {
            val caller = frames[index(frames.size)]
            val sub = handle(caller, int()) as? Subtask ?: malformedState("invalid task parent")
            if (!outstanding.remove(sub) || caller[sub.def.function] !== entry || (sub.state == 1) != started) {
                malformedState("unmatched nested task")
            }
            ComponentTask(entry, sub::inputs, sub::resolve).also { sub.task = it }
        }
        task.started = started
        task.cancelling = cancelling
        task.delivered = delivered
        task
    }

    private fun thread(tasks: List<ComponentTask>, stacks: List<GuestSuspended>): GuestThread = with(source) {
        val task = tasks[index(tasks.size)]
        val frame = task.frame
        val id = int()
        val entry = if (flag()) address(runtime) else null
        if (entry != null && frame.plan.steps.none { (_, op) -> op is Builtin && op.entryType == entry.type }) {
            malformedState("invalid thread entry type")
        }
        val argument = if (entry?.type?.params?.single() == ValType.I64) long() else int().address()
        if (entry == null && argument != 0L) malformedState("unexpected implicit thread argument")
        val thread = GuestThread(task, entry, argument, id)
        context(frame, thread.context)
        thread.suspended = flag()
        val exclusive = flag()
        thread.callbackYield = flag()
        val waitSet = int()
        if (waitSet != 0) thread.callbackSet = frame.waitSet(waitSet).also { it.waiters++ }
        val stack = index(stacks.size + 1)
        val callback = thread.callbackYield || waitSet != 0
        if (exclusive != (entry == null && task.started && task.needsExclusive && !callback)) {
            malformedState("invalid component thread exclusivity")
        }
        if (exclusive) {
            if (frame.exclusive != null) malformedState("duplicate exclusive thread")
            frame.exclusive = thread
        }
        if (callback) {
            if (entry != null || task.def.options.callback == null || stack != 0 || thread.callbackYield && waitSet != 0) {
                malformedState("invalid callback wait")
            }
        } else if (stack != 0) {
            val saved = stacks[stack - 1]
            thread.continuation = saved
            restoreWait(thread, saved)
        } else if (entry == null && task.started) malformedState("missing component continuation")
        thread
    }

    /** The checked pending import determines how to deliver the event without replaying the call. */
    private fun restoreWait(thread: GuestThread, stack: GuestSuspended) {
        val frame = thread.frame
        val op = blocked(frame, stack)
        val args = stack.pending.arguments()
        when (op.op) {
            0x20 -> {
                val set = frame.waitSet(args[0].i32())
                thread.waiting = set
                set.waiters++
                thread.poll = WaitPoll(frame, op, set, args[1].bits())
            }
            0x06, in 0x0f..0x12, in 0x16..0x19 -> {
                val wait = handle(frame, args[0].i32()) as? Waitable ?: malformedState("invalid blocked channel")
                if (op.options.async || wait.set != null || wait.syncWait || (op.op == 6) != (wait is Subtask)) {
                    malformedState("invalid synchronous wait")
                }
                if (wait is ChannelEnd) {
                    val action = (op.op - 0x0e) % 7
                    if (!wait.copying || (action % 2 == 1) != wait.readable || !wait.wire.equivalent(checkNotNull(op.data)) ||
                        wait.cancelling != (action > 2)
                    ) malformedState("synchronous channel mismatch")
                    val buffer = wait.buffer
                    if (action <= 2 && buffer != null && (buffer.abi.options !== op.options ||
                        buffer.address != args[1].bits() || wait.stream && buffer.length.toLong() != args[2].bits())
                    ) malformedState("synchronous buffer mismatch")
                } else if (wait is Subtask && (!wait.cancelling || wait.delivered)) malformedState("invalid subtask wait")
                wait.syncWait = true
                thread.waiting = wait
            }
            0x0c, in 0x29..0x2d -> Unit
            else -> malformedState("unexpected suspended canonical operation")
        }
    }
}
