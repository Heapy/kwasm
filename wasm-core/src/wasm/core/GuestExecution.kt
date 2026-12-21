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
    private var currentAddress: GuestFunctionAddress? = null

    internal val atBoundary: Boolean get() = !active && parked.isEmpty()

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
        if (parked.size + store.suspendedGuests.size >= maxStacks) throw ExecutionTrap(TrapKind.CALL_STACK_EXHAUSTED, "too many parked Core stacks")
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

    /** Yield at a canonical host import without retaining a Kotlin continuation. */
    public fun suspendCurrent(): Nothing {
        check(active && store.status.value == StoreStatus.InHostImport)
        if (parked.size + store.suspendedGuests.size >= maxStacks) {
            throw ExecutionTrap(TrapKind.CALL_STACK_EXHAUSTED, "too many suspended Core stacks")
        }
        val stack = unused.removeLastOrNull() ?: ExecutionStack(store.config.limits, store.code)
        val state = store.switchStack(Store.ParkedStack(stack, null, null, StoreStatus.Running))
        val suspended = GuestSuspended(checkNotNull(currentAddress), state)
        store.suspendedGuests.add(suspended)
        throw suspended
    }

    /** Complete the import exactly once, then resume at the instruction following the call. */
    public suspend fun resume(guest: GuestSuspended, results: List<Value>): List<Value> {
        requireAccess()
        if (active) return park { invoke(guest.address, results, guest) }
        return invoke(guest.address, results, guest)
    }

    private suspend fun invoke(
        address: GuestFunctionAddress,
        args: List<Value>,
        suspended: GuestSuspended? = null,
    ): List<Value> {
        val instance = address.instance
        val index = address.functionIndex
        val type = address.type
        if (suspended == null) requireArguments(instance, type, args, index)
        store.ensureInvocationActive()
        val previous = currentAddress
        currentAddress = address
        active = true
        try {
            if (suspended != null) {
                check(store.suspendedGuests.remove(suspended)) { "stale or foreign guest stack" }
                val state = suspended.state
                val unusedStack = store.switchStack(state).stack
                if (unused.size < 4) unused.addLast(unusedStack)
                store.leaveHostImport()
                finishHostImport(checkNotNull(state.owner), checkNotNull(state.pending).functionIndex, args)
            } else {
                store.gcHeap.checkBoundary(args)
                if (instance.prepareCall(index, tail = false, arguments = args)) {
                    store.invokePendingImport(entryCheckpoint = true)
                } else if (store.config.checkpointMode == CheckpointMode.Enabled) {
                    store.entryCheckpoint()
                }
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
            currentAddress = previous
            active = false
            store.stack.clear()
        }
    }
}

/** A detached stack is a GC root until resumed or discarded by the owning scheduler. */
@InternalKwasmApi
public class GuestSuspended internal constructor(
    public val address: GuestFunctionAddress,
    internal val state: Store.ParkedStack,
) : Throwable() {
    public val owner: Instance get() = checkNotNull(state.owner)
    public val pending: RuntimePendingImportSnapshot get() = checkNotNull(state.pending)

    public fun discard() {
        if (address.instance.store.suspendedGuests.remove(this)) state.stack.clear()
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
            beginInvocation(context[Job], component = true)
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
