package io.heapy.kwasm.tck

import io.heapy.kwasm.GuestThreads
import io.heapy.kwasm.Instance
import io.heapy.kwasm.Store
import io.heapy.kwasm.ThreadProgress
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import kotlinx.coroutines.delay
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration.Companion.nanoseconds

/** The script continuation only interprets WAST. All guest stacks are held by GuestThreads. */
internal class ScriptTask : Continuation<Unit> {
    override val context = EmptyCoroutineContext
    var result: Result<Unit>? = null
        private set
    var parent: Continuation<Unit>? = null

    override fun resumeWith(result: Result<Unit>) {
        this.result = result
        parent?.resumeWith(result)
        parent = null
    }
}

internal class ScriptThreads(store: Store) {
    private val group = GuestThreads(store, quantum = 7)
    private val calls = mutableMapOf<Int, Continuation<List<Value>>>()
    private val tasks = mutableListOf<ScriptTask>()

    fun start(scope: ScriptModules, command: WastCommand.Thread, execute: suspend ScriptModules.(WastCommand) -> Unit) {
        val child = ScriptModules(scope.store, worker = true)
        command.sharedModule?.let { name -> child.installInstance(name, scope.resolveActionInstance(name)) }
        val task = ScriptTask()
        tasks += task
        scope.threads[null] = task
        command.name?.let { scope.threads[it.removePrefix("$")] = task }
        val body: suspend () -> Unit = {
            for (nested in command.commands) child.execute(nested)
        }
        body.startCoroutine(task)
    }

    suspend fun join(scope: ScriptModules, name: String?) {
        val task = checkNotNull(scope.threads[name?.removePrefix("$")]) { "unknown WAST thread $name" }
        task.result?.let { return it.getOrThrow() }
        if (scope.worker) {
            suspendCoroutine<Unit> { task.parent = it }
        } else {
            while (task.result == null) advance()
            checkNotNull(task.result).getOrThrow()
        }
    }

    suspend fun invoke(instance: Instance, index: Int, args: List<Value>, worker: Boolean): List<Value> {
        val id = group.start(instance, index, args)
        if (worker) return suspendCoroutine { calls[id] = it }
        while (true) {
            group.takeResult(id)?.let { return it }
            advance()
        }
    }

    suspend fun finish() {
        while (tasks.any { it.result == null }) advance()
        for (task in tasks) checkNotNull(task.result).getOrThrow()
        group.close()
    }

    private suspend fun advance() {
        val state = try {
            group.run(1)
        } catch (trap: WasmTrap) {
            val caller = calls.remove(group.lastTrappedThread) ?: throw trap
            caller.resumeWithException(trap)
            return
        }
        for (id in calls.keys.toList()) {
            val result = group.takeResult(id) ?: continue
            checkNotNull(calls.remove(id)).resume(result)
        }
        when (state) {
            ThreadProgress.Deadlocked -> if (group.progress() == ThreadProgress.Deadlocked) {
                error("WAST thread deadlock")
            }
            is ThreadProgress.Timer -> if (group.progress() is ThreadProgress.Timer) delay(state.remainingNanos.nanoseconds)
            ThreadProgress.Complete, ThreadProgress.Ready -> Unit
        }
    }
}
