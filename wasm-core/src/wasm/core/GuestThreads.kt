package io.heapy.kwasm

import io.heapy.kwasm.binary.ExportDesc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource

/** State observed by the host at the end of a scheduling run. */
@ExperimentalKwasmApi
public sealed interface ThreadProgress {
    public data object Ready : ThreadProgress
    public data object Complete : ThreadProgress
    public data object Deadlocked : ThreadProgress
    public data class Timer(public val remainingNanos: Long) : ThreadProgress
}

internal class ThreadTask(
    val id: Int,
    val instance: Instance,
    val index: Int,
    val stack: ExecutionStack,
    var budget: Int,
    var wait: AtomicWait? = null,
    var remainingNanos: Long = -1,
) {
    val parked = Store.ParkedStack(stack, null, null, StoreStatus.Running)
}

/** Nondecreasing nanoseconds with an arbitrary origin, sampled only by the Store owner. */
@ExperimentalKwasmApi
public fun interface GuestThreadClock {
    public fun nowNanos(): Long

    public companion object {
        public fun monotonic(): GuestThreadClock {
            val origin = TimeSource.Monotonic.markNow()
            return GuestThreadClock { origin.elapsedNow().inWholeNanoseconds }
        }
    }
}

/**
 * A single executor owns all guest stacks and all direct memory access. The host may
 * read or mutate shared memory only at a stopped boundary or inside a synchronous
 * import. Keep no borrowed views across growth, suspension or a handoff.
 */
@ExperimentalKwasmApi
public class GuestThreads(
    public val store: Store = Store(StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = Long.MAX_VALUE)),
    public val quantum: Int = 16_384,
    public val maxThreads: Int = 256,
    private val clock: GuestThreadClock = GuestThreadClock.monotonic(),
) {
    public val instances: List<Instance> get() = store.threadMembers(this)

    private val ready = ArrayDeque<ThreadTask>()
    private val waiting = mutableListOf<ThreadTask>()
    private val finished = mutableMapOf<Int, ReturnedThread>()
    private var active: ThreadTask? = null
    /** Set before a trap leaves run. Trapping discards that thread only. */
    public var lastTrappedThread: Int = 0
        private set
    private var nextId = 1
    private var lastTime = clock.nowNanos()
    private var closed = false
    private var updating = false

    init {
        require(quantum > 0 && maxThreads > 0)
        require(store.config.fuelEnabled && store.config.checkpointMode == CheckpointMode.Enabled) {
            "cooperative threads require the execution meter and checkpoints"
        }
        store.requireNotRunning()
        check(store.threadGroup == null && !store.componentGraph && !store.hasRestoredExecution)
        store.threadGroup = this
    }

    /** Enqueue a local function. A thread-spawn import can use this same entry point. */
    public fun start(instance: Instance, export: String, arguments: List<Value> = emptyList()): Int {
        val function = (instance.export(export)?.desc as? ExportDesc.Function)
            ?: throw IllegalArgumentException("missing thread entry $export")
        return start(instance, function.index, arguments)
    }

    public fun start(instance: Instance, index: Int, arguments: List<Value> = emptyList()): Int = update {
        check(!closed && store.job.isActive && !store.storage.restoring)
        if (active == null) {
            store.requireNotRunning()
            check(store.status.value == StoreStatus.Idle)
        } else check(store.status.value == StoreStatus.InHostImport)
        require(instance.store === store && index in instance.module.importedFunctionCount until instance.functionCount)
        check(ready.size + waiting.size + finished.size + (if (active == null) 0 else 1) < maxThreads &&
            nextId < Int.MAX_VALUE) { "thread limit reached" }
        val type = instance.functionType(index)
        val count = arguments.size
        if (count != type.params.size) throw LinkException("thread entry $index expects ${type.params.size} arguments, got $count")
        val inputs = List(count) { arguments[it] }
        check(store.job.isActive && !store.storeCancellationPending)
        requireArguments(instance, type, inputs, index)
        store.gcHeap.checkBoundary(inputs)
        val task = ThreadTask(nextId, instance, index, ExecutionStack(store.config.limits, store.code), quantum)
        val old = store.switchStack(task.parked)
        try {
            check(!instance.prepareCall(index, tail = false, arguments = inputs))
        } finally {
            store.switchStack(old)
        }
        ready.addLast(task)
        nextId++
        task.id
    }

    /** Collect a completed thread once, releasing its result references and thread slot. */
    public fun takeResult(id: Int): List<Value>? {
        requireIdle()
        return finished.remove(id)?.values
    }

    public fun cancel(id: Int): Boolean {
        requireIdle()
        return ready.removeAll { it.id == id } || waiting.removeAll { it.id == id } || finished.remove(id) != null
    }

    public fun close() {
        requireIdle()
        ready.clear()
        waiting.clear()
        finished.clear()
        store.threadGroup = null
        closed = true
    }

    // The host can supply a lazy argument list or a clock that calls back into this scheduler.
    // Only the explicit spawn boundary inside a running guest import allows a nested operation.
    private inline fun <T> update(action: () -> T): T {
        check(!updating) { "thread group is already being updated" }
        updating = true
        return try { action() } finally { updating = false }
    }

    private fun requireIdle() {
        store.requireNotRunning()
        check(!updating && !closed && store.status.value == StoreStatus.Idle) { "thread group is not idle" }
    }

    internal fun visitReferences(trace: HeapTrace) {
        for (task in ready) task.stack.visitReferences(trace)
        for (task in waiting) task.stack.visitReferences(trace)
        for (values in finished.values) trace.values(values.values)
    }

    /** Run ready threads in FIFO order. Return instead of blocking the host on a timer or deadlock. */
    public suspend fun run(turns: Int = Int.MAX_VALUE): ThreadProgress {
        require(turns > 0)
        requireIdle()
        return try {
            store.executeGated {
                store.beginInvocation(currentCoroutineContext()[Job], component = true)
                try {
                    var budget = turns
                    while (true) {
                        store.ensureInvocationActive()
                        advanceTimers()
                        if (ready.isEmpty() || budget-- == 0) break
                        runTurn(ready.removeFirst())
                    }
                    currentProgress()
                } catch (cancelled: CancellationException) {
                    store.poison()
                    throw cancelled
                } finally {
                    if (!store.poisoned) store.finishInvocation()
                }
            }
        } catch (failure: HostImportFailure) {
            throw failure.original
        }
    }

    public fun progress(): ThreadProgress {
        requireIdle()
        return update {
            advanceTimers()
            currentProgress()
        }
    }

    private fun currentProgress(): ThreadProgress {
        if (ready.isNotEmpty()) return ThreadProgress.Ready
        if (waiting.isEmpty()) return ThreadProgress.Complete
        var nearest = -1L
        for (task in waiting) {
            if (task.remainingNanos >= 0 && (nearest < 0 || task.remainingNanos < nearest)) nearest = task.remainingNanos
        }
        return if (nearest < 0) ThreadProgress.Deadlocked else ThreadProgress.Timer(nearest)
    }

    private suspend fun runTurn(task: ThreadTask) {
        val old = store.switchStack(task.parked)
        active = task
        store.meter.beginTurn(task.budget)
        task.budget = quantum
        try {
            store.gcHeap.checkBoundary()
            store.entryCheckpoint()
            if (store.config.listener == null && store.meter.costs == null) task.stack.markResumedLoops()
            Interpreter.run(store)
            store.checkPendingCancellation()
            val wait = store.atomicWait
            if (wait != null) {
                // Reserve the result at the already paid next PC. A notification
                // leaves zero in place. Timeout writes two before re-enqueuing.
                task.stack.values.addLastI32(0)
                task.stack.ensureValueLimit()
                advanceTimers()
                task.wait = wait
                task.remainingNanos = wait.timeoutNanos
                waiting.add(task)
            } else if (task.stack.frames.isEmpty()) {
                finished[task.id] = ReturnedThread(task.instance, task.index, task.stack.values.toList())
            } else {
                check(store.meter.exhaustedTurn)
                ready.addLast(task)
            }
        } catch (trap: WasmTrap) {
            lastTrappedThread = task.id
            val enriched = enrichTrap(store, trap)
            store.config.listener?.onTrap(task.instance, enriched)
            throw enriched
        } finally {
            store.atomicWait = null
            store.meter.endTurn()
            active = null
            store.switchStack(old)
        }
    }

    internal fun capture(members: List<Instance>): ThreadCapture {
        if (updating) throw SnapshotStateException("thread group is being updated")
        advanceTimers()
        val owners = members.withIndex().associate { it.value to it.index }
        val threads = buildList {
            fun addTask(task: ThreadTask, budget: Int) {
                val wait = task.wait
                val instance = task.instance
                add(ThreadState(
                    task.id, owners.getValue(instance), task.index,
                    if (wait != null) ThreadPhase.Waiting else ThreadPhase.Ready, budget,
                    task.stack.threadSegments(owners),
                    if (wait == null) -1 else task.stack.frames.last().instance.memories.indexOf(wait.memory),
                    wait?.address ?: 0L, if (wait == null) -1L else task.remainingNanos.coerceAtLeast(-1L),
                ))
            }
            // A paused turn has priority over the FIFO only while it still has work left.
            val current = active
            if (current != null && store.meter.remainingTurn > 0) addTask(current, store.meter.remainingTurn.toInt())
            for (task in ready) addTask(task, task.budget)
            if (current != null && store.meter.remainingTurn == 0L) addTask(current, quantum)
            for (task in waiting) addTask(task, task.budget)
            for ((id, result) in finished) {
                add(ThreadState(
                    id, owners.getValue(result.instance), result.index, ThreadPhase.Returned, quantum,
                    listOf(ThreadSegment(owners.getValue(result.instance), result.instance.stackState(null, result.values))),
                ))
            }
        }
        return ThreadCapture(members, nextId, store.fuel, store.meter.remaining, threads)
    }

    internal fun install(tasks: List<ThreadTask>, next: Int) {
        check(nextId == 1 && active == null && !closed)
        lastTime = clock.nowNanos()
        nextId = next
        for (task in tasks) when {
            task.stack.frames.isEmpty() ->
                finished[task.id] = ReturnedThread(task.instance, task.index, task.stack.values.toList())
            task.wait != null -> waiting.add(task)
            else -> ready.addLast(task)
        }
    }

    private fun advanceTimers() {
        val now = clock.nowNanos()
        check(now >= lastTime) { "non-monotonic guest thread clock" }
        // A nondecreasing virtual clock can advance by more than Long.MAX_VALUE.
        // Such a step expires every finite wait, even across a negative origin.
        val delta = now - lastTime
        val elapsed = if (delta < 0L) Long.MAX_VALUE else delta
        lastTime = now
        if (elapsed == 0L || waiting.isEmpty()) return
        waiting.removeAll { task ->
            when {
                task.remainingNanos < 0 -> false
                task.remainingNanos > elapsed -> {
                    task.remainingNanos -= elapsed
                    false
                }
                else -> {
                    task.stack.values.setI32(task.stack.values.lastIndex, 2)
                    task.wait = null
                    ready.addLast(task)
                    true
                }
            }
        }
    }

    internal fun notify(memory: MemoryInstance, address: Long, count: Long): Int {
        if (count == 0L || waiting.isEmpty()) return 0
        advanceTimers()
        var woken = 0
        waiting.removeAll { task ->
            val wait = checkNotNull(task.wait)
            if (woken < count && wait.memory === memory && wait.address == address) {
                task.wait = null
                ready.addLast(task)
                woken++
                true
            } else false
        }
        return woken
    }
}

internal suspend fun Store.awaitSolitaryWait() {
    val wait = checkNotNull(atomicWait)
    beginAtomicWait()
    if (wait.timeoutNanos < 0) awaitCancellation()
    delay(wait.timeoutNanos.nanoseconds)
    finishAtomicWait(2)
}
