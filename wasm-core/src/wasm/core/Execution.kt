package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

internal suspend fun Instance.invokeFunction(
    functionIndex: Int,
    arguments: List<Value> = emptyList(),
): List<Value> = execute(functionIndex, arguments)

internal suspend fun Instance.resumeExecution(): List<Value> = execute(null, emptyList())

/** All public entry points share this boundary. A null index continues installed frames. */
private suspend fun Instance.execute(index: Int?, arguments: List<Value>): List<Value> {
    try {
        return withContext(store.executionContext(currentCoroutineContext())) {
            executeConfined(index, arguments, currentCoroutineContext()[Job])
        }
    } catch (failure: HostImportFailure) {
        throw failure.original
    }
}

private suspend fun Instance.executeConfined(index: Int?, arguments: List<Value>, job: Job?): List<Value> {
    val type: FuncType?
    val replay = if (index == null) {
        type = null
        store.beginRestoredInvocation(this, job)
    } else {
        type = functionType(index)
        requireArguments(this, type, arguments, index)
        store.beginInvocation(job)
        null
    }
    try {
        val expected = type?.results ?: store.stack.frames.firstOrNull()?.type?.results
            ?: replay?.let { functionType(it.functionIndex).results }.orEmpty()
        if (index == null) store.ensureInvocationActive()
        val inputs = replay?.arguments() ?: arguments
        store.gcHeap.checkBoundary(inputs)
        if (replay != null) {
            store.pauseBeforeImportReplay(this, replay)
            store.enterHostImport(this, replay)
            store.invokePendingImport()
        } else if (index != null) {
            if (prepareCall(index, tail = false, arguments = inputs)) {
                store.invokePendingImport(entryCheckpoint = true)
            } else if (store.config.checkpointMode == CheckpointMode.Enabled) {
                store.entryCheckpoint()
            }
        }
        Interpreter.run(store)
        store.checkPendingCancellation()
        if (store.stack.values.size != expected.size) {
            throw ExecutionTrap(
                TrapKind.UNREACHABLE_PARENT,
                "function returned ${store.stack.values.size} values, expected ${expected.size}",
            )
        }
        return store.stack.values.toList()
    } catch (cancelled: CancellationException) {
        store.poison()
        throw cancelled
    } catch (trap: WasmTrap) {
        val enriched = enrichTrap(store, trap)
        store.config.listener?.onTrap(this, enriched)
        throw enriched
    } finally {
        if (!store.poisoned) store.finishInvocation()
    }
}

internal fun requireArguments(
    instance: Instance,
    type: FuncType,
    arguments: List<Value>,
    functionIndex: Int,
) {
    if (arguments.size != type.params.size) {
        throw LinkException(
            "function $functionIndex argument arity ${arguments.size} does not match ${type.params.size}",
        )
    }
    val typeContext = instance.functionTypeContext(functionIndex)
    arguments.forEachIndexed { index, value ->
        if (!value.matches(type.params[index], typeContext)) {
            throw LinkException(
                "function $functionIndex argument $index has ${value.describeType()}, expected ${type.params[index]}",
            )
        }
    }
}

internal fun enrichTrap(store: Store, trap: WasmTrap): WasmTrap {
    if (trap.guestStack.isNotEmpty()) return trap
    val frame = store.stack.frames.lastOrNull()
    return ExecutionTrap(
        kind = trap.kind,
        detail = trap.detail,
        functionIndex = frame?.functionIndex,
        functionName = frame?.functionName,
        guestStack = store.stack.trace(),
    )
}

/*
 * Prevent the withContext boundary used by the execution gate from applying
 * coroutine stack-trace recovery directly to an embedder's exception. The
 * deliberately non-standard constructor shape keeps this carrier from
 * being copied; the public boundary then rethrows the exact host object.
 */
internal class HostImportFailure(
    val original: Throwable,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) : RuntimeException()
