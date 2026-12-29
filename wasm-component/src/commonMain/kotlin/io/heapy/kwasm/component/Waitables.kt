package io.heapy.kwasm.component

import io.heapy.kwasm.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

internal const val BLOCKED = -1
internal class Event(val code: Int, val index: Int = 0, val payload: Int = 0) {
    fun args() = listOf(Value.I32(code), Value.I32(index), Value.I32(payload))
}

internal class WaitSet : Handle(object : ComponentResource {}) {
    val members = linkedSetOf<Waitable>()
    var waiters = 0

    fun ready(): Boolean = members.any { it.pending != null }
    suspend fun take(): Event = members.firstOrNull { it.pending != null }?.take() ?: Event(0)
}

internal open class Waitable(value: ComponentResource = object : ComponentResource {}) : Handle(value) {
    var index: Int = 0
    var set: WaitSet? = null
    var syncWait = false
    var pending: Event? = null

    fun join(target: WaitSet?) {
        if (syncWait) trap("waitable has a synchronous waiter")
        set?.members?.remove(this)
        set = target
        target?.members?.add(this)
    }

    open suspend fun take(): Event {
        val event = pending ?: trap("no pending event")
        pending = null
        return event
    }

    fun block(thread: GuestThread): Nothing {
        if (set != null || syncWait) trap("cannot block on a joined waitable")
        syncWait = true
        thread.waiting = this
        thread.pause()
    }
}

internal fun Activation.waitSet(index: Int): WaitSet =
    handles[index] as? WaitSet ?: trap("expected waitable set $index")

internal suspend fun Activation.waitable(op: Builtin, args: List<Value>): List<Value> {
    if (op.op == 0x1f) return i32(handles.add(WaitSet()))
    val id = args.first().i32()
    if (op.op == 0x23) {
        val target = args[1].i32()
        val entry = handles[id] as? Waitable ?: trap("expected waitable $id")
        entry.join(if (target == 0) null else waitSet(target))
        return emptyList()
    }
    val set = waitSet(id)
    if (op.op == 0x22) {
        if (set.members.isNotEmpty() || set.waiters != 0) trap("waitable set is in use")
        handles.remove(id)
        return emptyList()
    }
    val ptr = args[1].bits()
    val poll = WaitPoll(this, op, set, ptr)
    runtime.scheduler.collect()
    if (op.op == 0x21 || set.ready()) return poll.take()
    set.waiters++
    val thread = runtime.scheduler.thread
    thread.waiting = set
    thread.poll = poll
    thread.pause()
}

internal class WaitPoll(frame: Activation, op: Builtin, val set: WaitSet, private val ptr: Long) {
    private val storage = CanonicalMemory(frame, op.options)

    init { storage.check(ptr, 4, 8) }

    suspend fun take(): List<Value> {
        val e = set.take()
        storage.memory.storeI32(ptr, e.index)
        storage.memory.storeI32(ptr + 4, e.payload)
        return i32(e.code)
    }
}

internal class Subtask(
    val abi: CanonicalABI,
    val def: Lower,
    val values: List<Value>,
) : Waitable() {
    private val signature = def.type
    var operation: ComponentOperation? = null
    var state = 0
    var delivered = false
    var cancelling = false
    var task: ComponentTask? = null
    var job: Job? = null

    suspend fun launch(action: suspend () -> Any? = { checkNotNull(operation).resume() }) {
        job = abi.frame.runtime.scheduler.hostCall(action) { result ->
            operation = null
            val failed = result.exceptionOrNull()
            if (failed is CancellationException && cancelling) resolve(null)
            else resolve(result.getOrThrow())
        }
    }

    fun inputs(): List<Any?> {
        val args = abi.lift(signature.arguments, values, 4) as List<*>
        abi.scope.transfer()
        state = 1
        if (index != 0) pending = Event(1, index, state)
        return args
    }

    suspend fun resolve(value: Any?) {
        if (state >= 2) trap("subtask already resolved")
        if (value == null) {
            if (!cancelling) trap("unexpected subtask cancellation")
            state = if (state == 0) 3 else 4
        } else {
            val ptr = if (signature.result.layout(def.options.pointer).flat.isEmpty()) null else values.last().bits()
            abi.frame.guarded { abi.lower(signature.result, value, 0, ptr) }
            abi.scope.transfer()
            state = 2
        }
        pending = Event(1, index, state)
    }

    override suspend fun take(): Event {
        if (state >= 2) {
            abi.scope.finish(true)
            delivered = true
        }
        return super.take()
    }

    override suspend fun dispose() {
        job?.cancel()
        if (!delivered) abi.scope.finish(false)
        syncWait = false
        join(null)
    }
}

internal suspend fun Activation.asyncLower(
    def: Lower, values: List<Value>, abi: CanonicalABI, target: ComponentFunction,
): List<Value> {
    val sub = Subtask(abi, def, values)
    try {
        if (target is Lifted) {
            sub.task = runtime.scheduler.start(target, sub::inputs, sub::resolve)
        } else sub.launch {
            // Reserve host capacity before lifting any owned arguments out of the guest.
            val args = sub.inputs()
            if (target is ResumableComponentFunction) {
                target.begin(args).also { sub.operation = it }.resume()
            } else target.call(args)
        }
        if (sub.state >= 2) return i32(sub.take().payload)
        handles.add(sub)
        return i32((sub.index shl 4) or sub.state)
    } catch (failure: Throwable) {
        sub.dispose()
        throw failure
    }
}

internal suspend fun Activation.subtask(op: Builtin, index: Int): List<Value> {
    val sub = handles[index] as? Subtask ?: trap("expected subtask $index")
    if (op.op == 0x0d) {
        if (!sub.delivered) trap("subtask result has not been delivered")
        sub.join(null)
        handles.remove(index)
        return emptyList()
    }
    if (sub.delivered || sub.cancelling || sub.set != null) trap("cannot cancel subtask $index")
    if (sub.state < 2) {
        sub.cancelling = true
        sub.pending = null
        sub.syncWait = true
        try {
            sub.task?.requestCancel()
            sub.job?.cancel()
            runtime.scheduler.collect()
        } finally {
            sub.syncWait = false
        }
        if (sub.state < 2) {
            if (op.options.async) return i32(BLOCKED)
            sub.block(runtime.scheduler.thread)
        }
    }
    return i32(sub.take().payload)
}
