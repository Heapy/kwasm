package io.heapy.kwasm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor

/**
 * A single invocation may alternate between several Core stacks. The outer entry owns
 * the execution gate, cancellation and meter. Only the component driver can switch
 * stacks at a host boundary, including when a canonical adapter calls guest realloc.
 */
@InternalKwasmApi
public class GuestExecution internal constructor(
    private val store: Store,
    private val interceptor: ContinuationInterceptor?,
    private val maxStacks: Int,
) {
    private val parked = mutableSetOf<Store.ParkedStack>()
    private val unused = ArrayDeque<ExecutionStack>()
    private var active = false

    internal fun visitReferences(trace: HeapTrace) {
        for (saved in parked) {
            saved.stack.visitReferences(trace)
            saved.pending?.let { trace.values(it.arguments()) }
        }
    }

    /** Park the current host call. The driver may run another guest until [block] returns. */
    public suspend fun <T> park(block: suspend () -> T): T {
        requireAccess()
        check(active && store.status.value == StoreStatus.InHostImport) { "expected a Core host call" }
        if (parked.size >= maxStacks) throw ExecutionTrap(TrapKind.CALL_STACK_EXHAUSTED, "too many parked Core stacks")
        val next = unused.removeLastOrNull() ?: ExecutionStack(store.config.limits, store.code)
        val saved = store.switchStack(Store.ParkedStack(next, null, null, StoreStatus.Running))
        parked.add(saved)
        active = false
        try {
            return block()
        } finally {
            check(!active) { "a guest is still running" }
            active = true
            parked.remove(saved)
            val finished = store.switchStack(saved)
            finished.stack.clear()
            if (unused.size < 4) unused.addLast(finished.stack)
        }
    }

    private suspend fun requireAccess() {
        check(store.guestExecution === this && currentCoroutineContext()[ContinuationInterceptor] === interceptor) {
            "guest call escaped its owning store execution"
        }
    }

    public suspend fun call(address: GuestFunctionAddress, arguments: List<Value>): List<Value> {
        requireAccess()
        require(address.instance.store === store) { "guest belongs to another store" }
        if (active) return park { invoke(address, arguments) }
        return invoke(address, arguments)
    }

    private suspend fun invoke(address: GuestFunctionAddress, args: List<Value>): List<Value> {
        val instance = address.instance
        val index = address.functionIndex
        val type = address.type
        requireArguments(instance, type, args, index)
        store.ensureInvocationActive()
        active = true
        try {
            store.gcHeap.checkBoundary(args)
            if (instance.prepareCall(index, tail = false, arguments = args)) {
                store.invokePendingImport(entryCheckpoint = true)
            } else if (store.config.checkpointMode == CheckpointMode.Enabled) {
                store.entryCheckpoint()
            }
            Interpreter.run(store)
            store.checkPendingCancellation()
            val results = store.stack.values
            if (results.size != type.results.size) {
                throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "unexpected guest result count")
            }
            return results.toList()
        } catch (trap: WasmTrap) {
            val enriched = enrichTrap(store, trap)
            store.config.listener?.onTrap(instance, enriched)
            throw enriched
        } catch (failure: HostImportFailure) {
            throw failure.original
        } finally {
            active = false
            store.stack.clear()
        }
    }
}

/** Enter once for the complete component operation. Ordinary Store entry stays non-reentrant. */
@InternalKwasmApi
public suspend fun <T> Store.withGuestExecution(maxStacks: Int, block: suspend (GuestExecution) -> T): T {
    require(maxStacks > 0)
    return try {
        withContext(executionContext(currentCoroutineContext())) {
            val context = currentCoroutineContext()
            val owner = GuestExecution(this@withGuestExecution, context[ContinuationInterceptor], maxStacks)
            beginInvocation(context[Job])
            componentGraph = true
            guestExecution = owner
            try {
                block(owner)
            } catch (cancelled: CancellationException) {
                poison()
                throw cancelled
            } catch (failure: Throwable) {
                throw HostImportFailure(failure, Unit)
            } finally {
                guestExecution = null
                if (!poisoned) finishInvocation()
            }
        }
    } catch (failure: HostImportFailure) {
        throw failure.original
    }
}
