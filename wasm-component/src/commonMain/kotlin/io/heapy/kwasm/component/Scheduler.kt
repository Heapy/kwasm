package io.heapy.kwasm.component

import io.heapy.kwasm.GuestFunctionAddress
import io.heapy.kwasm.GuestSuspended
import io.heapy.kwasm.Value
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore

internal fun i32(n: Int): List<Value> = listOf(Value.I32(n))

/** One queue per graph. Only the owner applies completed host operations to guest state. */
internal class Scheduler(val runtime: ComponentRuntime) {
    private val signals = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    val lifetime by lazy { SupervisorJob(runtime.store.job) }
    private val capacity = Semaphore(runtime.limits.maxTasks)
    private class Awaiting(val task: ComponentTask, val cancellationSent: Boolean)
    private val root = MutableStateFlow<Awaiting?>(null)
    val threads = mutableListOf<GuestThread>()
    var preferred: GuestThread? = null
    private val queued = MutableStateFlow(0)
    var jobs = 0
        private set
    // Running ancestors are temporarily absent from the queue during a nested lift.
    private var running = 0
    private var parked = false
    var restored: ComponentTask? = null
    val suspendedRoot: ComponentTask?
        get() {
            val waiting = root.value
            if (runtime.executing && (!parked || current != null || waiting == null) ||
                waiting != null && waiting.cancellationSent && !waiting.task.cancelling ||
                queued.value != 0 || preferred != null
            ) invalidState("component scheduler is not at a stable wait")
            return restored ?: waiting?.task
        }
    var current: GuestThread? = null
        private set
    val thread get() = current ?: trap("no running component thread")

    /** Bound every live host coroutine, including producers behind guest-owned futures. */
    suspend fun <T> startHost(action: suspend () -> T): Deferred<T> {
        if (!capacity.tryAcquire()) trap("too many asynchronous host operations")
        // Retain the store's segment interceptor. Only the owner applies results.
        val work = try {
            CoroutineScope(currentCoroutineContext() + lifetime).async(start = CoroutineStart.UNDISPATCHED) { action() }
        } catch (failure: Throwable) {
            capacity.release()
            throw failure
        }
        work.invokeOnCompletion { capacity.release() }
        return work
    }

    suspend fun <T> hostCall(
        action: suspend () -> T,
        complete: suspend (Result<T>) -> Unit,
    ): Job? {
        if (jobs >= runtime.limits.maxTasks) trap("too many asynchronous host operations")
        val work = startHost(action)
        suspend fun deliver() {
            val result = try {
                Result.success(work.await())
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
            complete(result)
        }
        if (work.isCompleted) {
            deliver()
            return null
        }
        jobs++
        work.invokeOnCompletion {
            enqueue {
                jobs--
                deliver()
            }
        }
        return work
    }

    private fun enqueue(action: suspend () -> Unit): Boolean {
        queued.update { it + 1 }
        if (signals.trySend {
            queued.update { it - 1 }
            action()
        }.isSuccess) return true
        queued.update { it - 1 }
        return false
    }

    fun post(action: suspend () -> Unit) {
        if (!enqueue(action)) trap("component scheduler closed")
    }

    suspend fun collect() {
        while (true) {
            val next = signals.tryReceive().getOrNull() ?: return
            next()
        }
    }

    suspend fun dispose() {
        lifetime.cancelAndJoin()
        signals.cancel()
        jobs = 0
        for (t in threads) t.exit()
        threads.clear()
        preferred = null
        restored = null
    }

    fun add(t: GuestThread): Boolean {
        if (threads.size >= runtime.limits.maxTasks - running) return false
        threads.add(t)
        return true
    }

    fun promote(other: GuestThread) {
        check(other.ready())
        preferred = other
    }

    /** At most one Core stack is executing. A turn ends at a yield, a wait or a return. */
    suspend fun run(t: GuestThread) {
        check(t.ready())
        val previous = current
        current = t
        threads.remove(t)
        if (preferred === t) preferred = null
        t.running = true
        running++
        try {
            t.step()
        } catch (saved: GuestSuspended) {
            t.continuation = saved
        } catch (failure: Throwable) {
            t.exit()
            t.task.failed(failure)
            throw failure
        } finally {
            running--
            current = previous
            t.running = false
            if (!t.done) threads.add(t)
        }
    }

    suspend fun drive(sync: Activation? = null, until: () -> Boolean) {
        while (!until()) {
            currentCoroutineContext().ensureActive()
            collect()
            if (until()) break
            fun eligible(t: GuestThread) = (sync == null || sync === t.frame) && t.ready()
            val next = preferred?.takeIf(::eligible) ?: threads.firstOrNull(::eligible)
            if (next != null) {
                run(next)
            } else {
                if (sync != null) trap("non-async component function would block")
                parked = true
                val nextSignal = try {
                    signals.receive()
                } finally {
                    parked = false
                }
                nextSignal()
            }
        }
    }

    suspend fun start(
        function: Lifted,
        input: () -> List<Any?>,
        resolved: suspend (Any?) -> Unit,
    ): ComponentTask {
        val task = ComponentTask(function, input, resolved)
        val queuedEntry = function.def.type.async && threads.any { it.frame === function.frame && !it.task.started }
        val t = GuestThread(task)
        if (!add(t)) {
            t.exit()
            trap("component task limit exceeded")
        }
        if (!queuedEntry && t.ready()) run(t)
        if (!function.def.type.async) drive(function.frame) { task.resolved }
        return task
    }

    suspend fun invoke(function: Lifted, args: List<Any?>): Any? {
        val outer = current == null
        val task = start(function, { args }) {}
        return await(task, outer)
    }

    suspend fun resume(): Any? {
        val task = restored ?: invalidState("no restored component invocation")
        restored = null
        for (frame in runtime.activations) {
            for (handle in frame.handles.slots.toList()) {
                when (handle) {
                    is Subtask -> if (handle.operation != null) handle.launch()
                    is ChannelEnd -> {
                        val transfer = handle.pipe?.transfer
                        if (!handle.readable && transfer != null && transfer.pending.isNotEmpty()) transfer.resume(handle)
                        if (handle.value is ByteTransfer && handle.pending == null) {
                            handle.buffer?.let { handle.readHost(it) }
                        }
                    }
                }
            }
        }
        return await(task, true)
    }

    private suspend fun await(task: ComponentTask, outer: Boolean): Any? {
        if (outer && !task.resolved) root.value = Awaiting(task, task.cancelling)
        try {
            drive { task.resolved }
            return task.result ?: throw ComponentCancelled()
        } finally {
            if (outer) root.value = null
        }
    }

    fun requestCancellation(): Boolean {
        val waiting = root.value ?: return false
        val task = waiting.task
        if (waiting.cancellationSent || !root.compareAndSet(waiting, Awaiting(task, true))) return false
        return enqueue {
            if (!task.resolved && !task.cancelling) task.requestCancel()
        }
    }
}

internal class Lifted(val frame: Activation, val def: Lift) : ComponentFunction {
    override suspend fun call(arguments: List<Any?>): Any? = frame.runtime.scheduler.invoke(this, arguments)
}

internal class ComponentTask(
    val function: Lifted,
    val input: () -> List<Any?>,
    val onResolve: suspend (Any?) -> Unit,
) {
    val frame = function.frame
    val def = function.def
    // A stackful lift supplies a separate linear-memory shadow stack for each call.
    val needsExclusive = def.type.async && (!def.options.async || def.options.callback != null)
    val scope = CallScope(frame)
    var started = false
    var resolved = false
    var result: Any? = null
    var cancelling = false
    var delivered = false

    suspend fun resolve(value: Any?) {
        if (resolved) trap("task already resolved")
        if (value == null && !delivered) trap("task.cancel without a delivered cancellation")
        scope.finish(success = true)
        result = value
        resolved = true
        onResolve(value)
    }

    suspend fun failed(failure: Throwable) {
        if (resolved) return
        try {
            scope.finish(success = false)
        } catch (other: Throwable) {
            failure.addSuppressed(other)
        }
    }

    suspend fun requestCancel() {
        if (resolved || cancelling) trap("task cannot be cancelled twice")
        cancelling = true
        // A backpressured entry or ready callback runs before subtask.cancel returns.
        val scheduler = frame.runtime.scheduler
        val implicit = scheduler.threads.firstOrNull { it.task === this && it.entry == null } ?: return
        if ((!started || implicit.callbackSet != null || implicit.callbackYield) && implicit.ready()) {
            scheduler.run(implicit)
        }
    }

    fun takeCancel(): Boolean {
        if (!cancelling || delivered) return false
        delivered = true
        return true
    }
}

internal class GuestThread(
    val task: ComponentTask,
    val entry: GuestFunctionAddress? = null,
    val argument: Long = 0,
    savedIndex: Int? = null,
) {
    val frame = task.frame
    val context = LongArray(2)
    val index = savedIndex?.also {
        if (it !in 1..frame.runtime.limits.maxTasks || frame.threads.put(it, this) != null) {
            invalidState("invalid restored thread index")
        }
    } ?: frame.newThread(this)
    private val implicit = entry == null
    private val def get() = task.def
    var continuation: GuestSuspended? = null
    var running = false
    var suspended = !implicit
    var done = false
    var callbackSet: WaitSet? = null
    var callbackYield = false
    var waiting: Handle? = null
    var poll: WaitPoll? = null

    private fun waitFor(): Boolean = when (val handle = waiting) {
        is WaitSet -> handle.ready()
        is Waitable -> handle.pending != null
        else -> true
    }

    fun ready(): Boolean = when {
        done || suspended || running -> false
        !implicit -> waitFor()
        !task.started -> !def.type.async || task.cancelling ||
            frame.pressure == 0 && (!task.needsExclusive || frame.exclusive == null)
        callbackSet != null || callbackYield -> frame.exclusive == null &&
            (task.cancelling && !task.delivered || callbackYield || callbackSet?.ready() == true)
        else -> waitFor()
    }

    fun pause(): Nothing = frame.runtime.execution.suspendCurrent()

    private suspend fun onWake(saved: GuestSuspended): List<Value> {
        val handle = waiting
        waiting = null
        return when (handle) {
            is WaitSet -> {
                handle.waiters--
                checkNotNull(poll).also { poll = null }.take()
            }
            is Waitable -> {
                handle.syncWait = false
                val type = saved.owner.imports.functions[saved.pending.functionIndex].type
                listOf(type.results.single().value(handle.take().payload.address()))
            }
            else -> i32(0)
        }
    }

    suspend fun step() {
        val saved = continuation
        val results = when {
            saved != null -> {
                val data = onWake(saved)
                continuation = null
                frame.runtime.execution.resume(saved, data)
            }
            entry != null -> frame.runtime.execution.call(entry, listOf(entry.type.params.single().value(argument)))
            task.started -> {
                if (frame.exclusive != null) trap("callback resumed without exclusive access")
                frame.exclusive = this
                val set = callbackSet
                if (set != null) set.waiters--
                callbackSet = null
                callbackYield = false
                val event = if (task.takeCancel()) Event(6) else set?.take() ?: Event(0)
                frame.invoke(checkNotNull(def.options.callback), event.args())
            }
            else -> {
                if (task.takeCancel()) {
                    task.resolve(null)
                    exit()
                    return
                }
                if (task.needsExclusive) frame.exclusive = this
                task.started = true
                val args = task.input()
                if (def.type.params.size != args.size) trap("wrong component argument count")
                val abi = CanonicalABI(task.scope, def.options)
                val flat = frame.guarded { abi.lower(def.type.arguments, args, 16) }
                task.scope.transfer()
                frame.invoke(def.function, flat)
            }
        }
        if (implicit) {
            if (!def.options.async) {
                val value = CanonicalABI(task.scope, def.options).lift(def.type.result, results, 1)
                def.options.post?.let { frame.guarded { frame.invoke(it, results) } }
                task.resolve(value)
            } else if (def.options.callback != null) {
                val packed = results.single().i32()
                when (packed and 15) {
                    0 -> Unit
                    1 -> callbackYield = true
                    2 -> {
                        val set = frame.waitSet(packed ushr 4)
                        set.waiters++
                        callbackSet = set
                    }
                    else -> trap("invalid callback code ${packed and 15}")
                }
                if (callbackYield || callbackSet != null) {
                    frame.exclusive = null
                    return
                }
            }
        }
        exit()
    }

    fun exit() {
        if (frame.exclusive === this) frame.exclusive = null
        frame.threads.remove(index)
        continuation?.discard()
        done = true
    }
}
