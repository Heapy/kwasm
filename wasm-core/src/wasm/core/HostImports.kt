package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import kotlinx.coroutines.CancellationException

internal fun Instance.prepareHostImport(index: Int, arguments: List<Value>?, tail: Boolean) {
    val type = functionType(index)
    if (arguments == null) store.controller.signals.counters?.regions?.call(store.stack.frames.last(), this, index)
    val values = arguments ?: store.stack.values.takeTop(type.params.size)
    requireArguments(this, type, values, index)
    if (tail) store.stack.values.truncate(store.stack.releaseLastFrame())
    // Observers and host code receive detached values. The original operands remain replayable.
    store.enterHostImport(this, RuntimePendingImportSnapshot(index, values))
}

internal suspend fun invokeHostImport(
    instance: Instance,
    pending: RuntimePendingImportSnapshot,
    entryCheckpoint: Boolean,
) {
    val store = instance.store
    val functionIndex = pending.functionIndex
    if (entryCheckpoint && store.config.checkpointMode == CheckpointMode.Enabled) {
        store.entryCheckpoint()
        // A completed checkpoint reports Running; the pending import
        // must remain externally visible until its host call returns.
        store.enterHostImport(instance, pending)
    }
    store.config.listener?.onCallStarted(instance, functionIndex, pending.arguments())
    store.checkPendingCancellation()
    val results =
        try {
            instance.callHost(functionIndex, pending.arguments())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (trap: WasmTrap) {
            throw trap
        } catch (failure: Throwable) {
            throw HostImportFailure(failure, Unit)
        } finally {
            store.leaveHostImport()
        }
    finishHostImport(instance, functionIndex, results)
}

internal fun finishHostImport(instance: Instance, functionIndex: Int, results: List<Value>) {
    val store = instance.store
    val type = instance.functionType(functionIndex)
    // A host can cancel and return synchronously. An exported host
    // function or tail call might never reach another guest checkpoint.
    store.checkPendingCancellation()
    requireResults(instance, type, results, functionIndex)
    store.stack.ensureResultCapacity(results.size)
    store.gcHeap.checkBoundary(results)
    for (result in results) {
        store.stack.values.addLast(result)
    }
    store.config.listener?.onCallFinished(instance, functionIndex, results.map { it.copyVector() })
}

private fun requireResults(
    instance: Instance,
    type: FuncType,
    results: List<Value>,
    functionIndex: Int,
) {
    if (results.size != type.results.size) {
        throw LinkException(
            "host function $functionIndex returned ${results.size} values, expected ${type.results.size}",
        )
    }
    val typeContext = instance.functionTypeContext(functionIndex)
    results.forEachIndexed { index, value ->
        if (!value.matches(type.results[index], typeContext)) {
            throw LinkException(
                "host function $functionIndex result $index has ${value.describeType()}, expected ${type.results[index]}",
            )
        }
    }
}
