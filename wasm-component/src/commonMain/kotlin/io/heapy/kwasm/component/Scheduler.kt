package io.heapy.kwasm.component

import io.heapy.kwasm.GuestFunctionAddress
import io.heapy.kwasm.GuestSuspended
import io.heapy.kwasm.Value
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow

internal fun i32(n: Int): List<Value> = listOf(Value.I32(n))

/** One queue per graph. Only the owner applies completed host operations to guest state. */
internal class Scheduler(val runtime: ComponentRuntime) {
    private val signals = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    val lifetime by lazy { SupervisorJob(runtime.store.job) }
    private val root = MutableStateFlow<ComponentTask?>(null)
    private val threads = mutableListOf<GuestThread>()
    private var preferred: GuestThread? = null
    private var jobs = 0
    var current: GuestThread? = null
        private set
    val thread get() = current ?: trap("no running component thread")

    suspend fun <T> hostCall(
        action: suspend () -> T,
        complete: suspend (Result<T>) -> Unit,
    ): Job? {
        if (jobs >= runtime.limits.maxTasks) trap("too many asynchronous host operations")
        // Retain the store's segment interceptor. A suspended host function may
        // finish on a different dispatcher, but cannot re-enter the interpreter.
        val scope = CoroutineScope(currentCoroutineContext() + lifetime)
        val work = scope.async(start = CoroutineStart.UNDISPATCHED) { action() }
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
            signals.trySend {
                jobs--
                deliver()
            }
        }
        return work
    }

    fun post(action: suspend () -> Unit) {
        if (signals.trySend(action).isFailure) trap("component scheduler closed")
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
        for (t in threads) t.continuation?.discard()
        threads.clear()
    }

    fun add(t: GuestThread): Boolean {
        if (threads.size >= runtime.limits.maxTasks) return false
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
        try {
            t.step()
        } catch (saved: GuestSuspended) {
            t.continuation = saved
        } catch (failure: Throwable) {
            t.exit()
            t.task.failed(failure)
            throw failure
        } finally {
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
                signals.receive().invoke()
            }
        }
    }

    suspend fun start(
        function: Lifted,
        input: () -> List<Any?>,
        resolved: suspend (Any?) -> Unit,
    ): ComponentTask {
        val task = ComponentTask(function, input, resolved)
        val t = GuestThread(task)
        if (!add(t)) trap("component task limit exceeded")
        if (t.ready()) run(t)
        if (!function.def.type.async) drive(function.frame) { task.resolved }
        return task
    }

    suspend fun invoke(function: Lifted, args: List<Any?>): Any? {
        val outer = current == null
        val task = start(function, { args }) {}
        if (outer && !task.resolved) root.value = task
        try {
            drive { task.resolved }
            return task.result ?: throw ComponentCancelled()
        } finally {
            if (outer) root.value = null
        }
    }

    fun requestCancellation(): Boolean {
        val task = root.value ?: return false
        return signals.trySend {
            if (!task.resolved && !task.cancelling) task.requestCancel()
        }.isSuccess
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

    fun requestCancel() {
        if (resolved || cancelling) trap("task cannot be cancelled twice")
        cancelling = true
    }

    fun takeCancel(): Boolean {
        if (!cancelling || delivered) return false
        delivered = true
        return true
    }
}

internal class GuestThread(
    val task: ComponentTask,
    private val entry: GuestFunctionAddress? = null,
    private val argument: Int = 0,
) {
    val frame = task.frame
    val context = IntArray(2)
    val index = frame.newThread(this)
    private val implicit = entry == null
    private val def get() = task.def
    var continuation: GuestSuspended? = null
    var running = false
    var suspended = !implicit
    var done = false
    private var callbackSet: WaitSet? = null
    private var callbackYield = false
    private var waitFor: () -> Boolean = { true }
    private var onWake: suspend () -> List<Value> = { i32(0) }

    fun ready(): Boolean = when {
        done || suspended || running -> false
        !implicit -> waitFor()
        !task.started -> !def.type.async || task.cancelling || frame.pressure == 0 && frame.exclusive == null
        callbackSet != null || callbackYield -> frame.exclusive == null &&
            (task.cancelling && !task.delivered || callbackYield || callbackSet?.ready() == true)
        else -> waitFor()
    }

    fun pause(
        condition: () -> Boolean = { true },
        result: suspend () -> List<Value> = { i32(0) },
    ): Nothing {
        waitFor = condition
        onWake = result
        frame.runtime.execution.suspendCurrent()
    }

    suspend fun step() {
        val saved = continuation
        val results = when {
            saved != null -> {
                val data = onWake()
                waitFor = { true }
                onWake = { i32(0) }
                continuation = null
                frame.runtime.execution.resume(saved, data)
            }
            entry != null -> frame.runtime.execution.call(entry, i32(argument))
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
                if (def.type.async) frame.exclusive = this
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
