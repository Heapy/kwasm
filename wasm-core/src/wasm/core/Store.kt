package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorCompiler
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Coarse store state suitable for monitoring and snapshot coordination.
 *
 * Suspension statuses are published from inside the store's gated execution
 * segments: [InHostImport], [Paused], and [WaitingForFuel] become externally
 * observable before the executing continuation actually parks and releases
 * the execution gate. A cross-thread observer that reacts to [Store.status]
 * alone can therefore call [Store.captureSnapshotState] while the segment is
 * still running and fail with "store execution has not parked". Await
 * [Store.awaitSnapshotCapturable] instead when the observation is meant to
 * precede a snapshot capture.
 */
@ExperimentalKwasmApi
public enum class StoreStatus {
    Idle,
    Running,
    Paused,
    WaitingForFuel,
    InHostImport,
    Poisoned,
}

/** Description of a host call while its suspend function is parked. */
@ExperimentalKwasmApi
public data class PendingImport(
    public val functionIndex: Int,
    public val arguments: List<Value>,
)

/**
 * Owner of all mutable runtime and execution state.
 *
 * A store is deliberately not re-entrant or thread-safe. Only [controller] is
 * safe to call externally while the owner coroutine is suspended.
 */
@ExperimentalKwasmApi
public class Store(
    public val config: StoreConfig = StoreConfig(),
    parentContext: CoroutineContext = EmptyCoroutineContext,
) {
    /** Lifetime job for executions launched through [scope]. */
    public val job: Job = SupervisorJob(parentContext[Job])
    /** Structured-concurrency scope owned by this store. */
    public val scope: CoroutineScope = CoroutineScope(parentContext + job)
    public val controller: StoreController = StoreController(config.initialFuel)
    internal val meter = ExecutionMeter(config, controller)
    /** Fuel remaining, including the burn of a slice that is still in flight. */
    public val fuel: Long get() = meter.fuel
    private val statusState = MutableStateFlow(StoreStatus.Idle)
    public val poisoned: Boolean get() = statusState.value == StoreStatus.Poisoned
    public val status: StateFlow<StoreStatus> = statusState.asStateFlow()
    /** A detached view. Editing a vector in it must not change a pending replay. */
    public val pendingImport: PendingImport?
        get() = currentPendingImport?.let { PendingImport(it.functionIndex, it.arguments()) }
    public val hasRestoredExecution: Boolean get() = restoredInstance != null
    /** When present, only the matching adapter can finish the restored call. */
    public val restoredHostProtocol: String? get() = hostCalls.restored?.participantId

    internal val gcHeap = GcHeap(this)
    internal val storage = StorageBudget(config.limits, gcHeap.guard)
    private val ownedInstances = mutableListOf<Instance>()
    private val participants = HostSnapshotRegistry()
    private val executionGate = StoreExecutionGate()
    internal val hostCalls = HostCallGate()
    private var currentPendingImport: RuntimePendingImportSnapshot? = null
    // Root and tail calls to a host function can park with no guest frames.
    private var pendingImportOwner: Instance? = null
    private var running: Boolean = false
    // Execution runs each invocation in a child created by withContext. The
    // store lifetime may end on another dispatcher while this child is parked.
    @kotlin.concurrent.Volatile
    internal var invocationJob: Job? = null
        private set
    private var invocationCancellationHandle: DisposableHandle? = null
    internal val storeCancellationPending: Boolean get() = controller.signals.storeCancelled
    private var restoredInstance: Instance? = null
    private var capturing: Instance? = null
    private var stateRevision: Long = 0

    internal val suspendedGuests = mutableSetOf<GuestSuspended>()
    internal var guestExecution: GuestExecution? = null
    internal var componentGraph = false
    internal var componentResume = false
    internal val code = ExecutionCode()
    internal var stack = ExecutionStack(config.limits, code)
        private set

    internal class ParkedStack(
        val stack: ExecutionStack,
        val pending: RuntimePendingImportSnapshot?,
        val owner: Instance?,
        val status: StoreStatus,
    )

    internal fun switchStack(next: ParkedStack): ParkedStack {
        val old = ParkedStack(stack, currentPendingImport, pendingImportOwner, statusState.value)
        stack = next.stack
        currentPendingImport = next.pending
        pendingImportOwner = next.owner
        statusState.value = next.status
        return old
    }

    internal fun executionContext(callerContext: CoroutineContext): CoroutineContext {
        // A blocking bridge can lose the caller's context. Fail before it waits on its own segment.
        requireNotRunning()
        hostCalls.requireAccess(callerContext)
        return StoreExecutionInterceptor(
            executionGate,
            callerContext[ContinuationInterceptor],
        )
    }

    internal fun requireNotRunning() {
        check(!storage.restoring) { "cannot execute during snapshot restoration" }
        check(!running) { "store is already executing and is confined to one coroutine at a time" }
    }

    /** A parked invocation still owns its host resources. Cancel and join it before disposal. */
    @InternalKwasmApi
    public fun requireHostShutdownAllowed() {
        check(!running && !hostCalls.busy) { "wait for the active invocation to finish before closing host resources" }
        check(capturing == null && !storage.restoring) { "cannot close host resources during snapshot capture or restore" }
        check(!hasRestoredExecution || !job.isActive) { "resume the restored execution or cancel its store first" }
    }

    init {
        observeStoreCancellation()
    }

    public fun addFuel(amount: Long): Unit = controller.addFuel(amount)

    public fun requestPause(): PauseHandle = controller.requestPause()

    /**
     * Cancel the store lifetime, its [scope], and the current interpreter invocation.
     * This also wakes a direct caller parked in a cancellable suspension.
     */
    public fun cancel() {
        controller.signals.cancelStore()
        scope.cancel("kwasm store lifetime ended")
    }

    /** Trace this store while idle or parked. This does not trigger a host GC. */
    public fun gcHeapStats(): GcHeapStats = inspectParked { gcHeap.stats() }

    /** Quota work so far. Reading the counters does not walk the heap. */
    public fun gcTraceStats(): GcTraceStats = inspectParked { gcHeap.traceStats() }

    /** Live storage, backing capacity and unconsumed adapter results across the store. */
    public fun storageStats(): StorageStats = inspectParked { storage.stats(resultBudget?.usage) }

    private var resultBudget: HostResultBudget? = null

    /** Obtained once when attaching a host adapter to this confined store. */
    @InternalKwasmApi
    public val hostResults: HostResultBudget
        get() = resultBudget ?: HostResultBudget(config).also { resultBudget = it }

    @InternalKwasmApi
    public fun snapshotStorageAllowance(replacing: Instance?): StorageAllowance {
        if (replacing != null) requireOwned(replacing)
        return storage.available(replacing)
    }

    /** Dispatch plans and primitive payload sizes in this store, excluding object headers and maps. */
    public fun codeCacheStats(): CodeCacheStats = inspectParked { code.stats() }

    /** Bind an optional first-party compiler before this store starts planning guest code. */
    @InternalKwasmApi
    public fun installVectorCompiler(compiler: VectorCompiler): Unit = inspectParked {
        val registers = code.registers
        check(registers.attempts == 0 && registers.vectorCompiler == null)
        registers.vectorCompiler = compiler
    }

    /** Entries after the resource guards, including direct calls, since store creation. */
    @InternalKwasmApi
    public val registerEntries: Long get() = inspectParked { code.registers.entries }

    /** Entries returning to a source instruction before completion. */
    @InternalKwasmApi
    public val registerExits: Long get() = inspectParked { code.registers.exits }

    private inline fun <T> inspectParked(block: () -> T): T {
        check(executionGate.tryAcquireCapture()) { "guest execution must be parked before inspection" }
        try {
            return block()
        } finally {
            executionGate.releaseCapture()
        }
    }

    internal fun visitHeapRoots(trace: HeapTrace, replacing: Instance?, initializer: ConstExprEvaluator?) {
        if (replacing != null && ownedInstances.size == 1 && initializer == null) return
        // Every sibling sees the new contents of any storage it shares with the target.
        val replacedTables = replacing?.tables?.toSet()
        val replacedGlobals = replacing?.globals?.toSet()
        for (instance in ownedInstances) {
            if (instance !== replacing) trace.instance(instance, replacedTables, replacedGlobals)
        }
        var current = initializer
        while (current != null) {
            trace.instance(current.instance, replacedTables, replacedGlobals)
            current.visitReferences(trace)
            current = current.parent
        }
        if (replacing != null) return
        for (guest in suspendedGuests) {
            guest.state.stack.visitReferences(trace)
            guest.state.pending?.let { trace.values(it.arguments()) }
        }
        guestExecution?.visitReferences(trace)
        stack.visitReferences(trace)
        currentPendingImport?.let { trace.values(it.arguments()) }
    }

    internal fun preflight(module: Module, imports: ResolvedImports) {
        if (capturing != null) throw InstantiationFailure("cannot instantiate during snapshot capture")
        storage.preflight(module, imports)
    }

    internal fun register(instance: Instance, participant: InstanceScopedHostSnapshotParticipant?) {
        // Initializers can call allocation listeners. Recheck both the id and storage limits
        // after their last callback, before publishing any part of the instance.
        val publish = participant?.let { participants.prepareRegistration(instance, it) }
        storage.attach(instance)
        publish?.invoke()
        ownedInstances.add(instance)
        gcHeap.guard?.valid = false
        stateRevision++
    }

    /**
     * Register host-owned state that must be captured with this store.
     *
     * Register outside of snapshot callbacks. Repeated registration is harmless.
     * A store-wide id cannot also be registered on an individual instance.
     */
    public fun registerHostSnapshotParticipant(participant: HostSnapshotParticipant) {
        registerHostSnapshotParticipantForInstance(instance = null, participant = participant)
    }

    /**
     * Register [participant] as state owned only by [instance].
     *
     * Different instances in one Store may use the same stable participant
     * identifier. A snapshot transaction selects only the registration bound
     * to the exact instance being captured or restored.
     */
    public fun registerHostSnapshotParticipant(
        instance: Instance,
        participant: InstanceScopedHostSnapshotParticipant,
    ) {
        requireOwned(instance)
        registerHostSnapshotParticipantForInstance(instance, participant)
    }

    private fun registerHostSnapshotParticipantForInstance(
        instance: Instance?,
        participant: HostSnapshotParticipant,
    ) {
        if (capturing != null || storage.restoring) {
            throw SnapshotStateException("cannot register host state during snapshot capture or restore")
        }
        val publish = participants.prepareRegistration(instance, participant) ?: return
        publish()
        stateRevision++
    }

    /**
     * Return the participant registered under [id], or `null`.
     *
     * This lookup lets a host module reuse Store-owned state without keeping a
     * process-wide side table that would retain completed stores. Like the
     * rest of Store state, callers must observe this only from the Store's
     * confined coroutine.
     */
    public fun hostSnapshotParticipant(
        id: String,
        instance: Instance? = null,
    ): HostSnapshotParticipant? {
        if (instance != null) requireOwned(instance)
        return participants.lookup(instance, id)
    }

    /** Check the directory before callbacks and each length before copying under the same gate. */
    @InternalKwasmApi
    public fun captureHostSnapshotState(
        instance: Instance,
        hooks: HostSnapshotHooks?,
        beforeCapture: ((List<String>) -> Unit)? = null,
        beforeCopy: ((String, Int) -> Unit)? = null,
    ): List<RuntimeHostSnapshot> {
        if (capturing !== instance) {
            throw SnapshotStateException("host state requires an active capture of the same instance")
        }
        return participants.capture(instance, hooks, beforeCapture, beforeCopy)
    }

    /** Each preparation is valid for one store revision and expires on its first commit. */
    internal fun prepareHostSnapshotRestore(
        snapshots: List<RuntimeHostSnapshot>,
        hooks: HostSnapshotHooks?,
        execution: PreparedExecution? = null,
    ): HostSnapshotRestore {
        if (execution != null) requireOwned(execution.instance)
        requireRestoreTarget()
        val preparedRevision = stateRevision
        val storageRevision = storage.revision
        val controlsUnchanged = controller.prepareRestoreGuard()
        val prepared = participants.prepare(execution, snapshots, hooks, ::requireRestoreTarget)
        var committed = false
        return HostSnapshotRestore {
            if (committed) {
                throw SnapshotStateException(
                    "prepared host snapshot restore has already been committed",
                )
            }
            requireRestoreTarget()
            if (stateRevision != preparedRevision || storage.revision != storageRevision || !controlsUnchanged()) {
                throw SnapshotStateException(
                    "prepared host snapshot restore is stale; Store state changed after preparation",
                )
            }
            // Invalidate this transaction and its siblings before entering
            // host code, which might re-enter or violate its no-throw contract.
            committed = true
            stateRevision++
            try {
                for (participant in prepared) {
                    participant.commit()
                    requireRestoreTarget()
                }
            } catch (failure: Throwable) {
                poison()
                throw failure
            }
        }
    }

    internal fun beginInvocation(callerJob: Job?, component: Boolean = false) {
        if (componentResume && !component) throw SnapshotStateException("resume the restored component first")
        if (poisoned) throw PoisonedStoreException()
        requireNotRunning()
        if (hasRestoredExecution && (stack.frames.isNotEmpty() || currentPendingImport != null || hostCalls.restored != null)) {
            throw SnapshotStateException("resume the restored execution before starting a new invocation")
        }
        running = true
        observeInvocationCancellation(callerJob)
        restoredInstance = null
        statusState.value = StoreStatus.Running
        takePendingImport()
        stack.clear()
        if (!componentResume) meter.renew()
        componentResume = false
        stateRevision++
    }

    internal fun requireRestoredInstance(instance: Instance) {
        if (!hasRestoredExecution) {
            throw SnapshotStateException("store has no restored execution to resume")
        }
        if (restoredInstance !== instance) {
            throw SnapshotStateException("the restored execution belongs to another instance")
        }
    }

    internal fun beginRestoredInvocation(instance: Instance, callerJob: Job?): RuntimePendingImportSnapshot? {
        if (poisoned) throw PoisonedStoreException()
        requireNotRunning()
        requireRestoredInstance(instance)
        hostCalls.beginResume()
        if (config.listener == null && meter.costs == null) stack.markResumedLoops()
        running = true
        observeInvocationCancellation(callerJob)
        restoredInstance = null
        statusState.value = StoreStatus.Running
        stateRevision++
        return takePendingImport()
    }

    internal fun finishInvocation() = endInvocation(StoreStatus.Idle)

    internal fun poison() = endInvocation(StoreStatus.Poisoned)

    private fun endInvocation(status: StoreStatus) {
        meter.publish()
        takePendingImport()
        stack.clear()
        running = false
        clearInvocationCancellation()
        restoredInstance = null
        statusState.value = status
        stateRevision++
    }

    internal fun isPendingImport(call: RuntimePendingImportSnapshot): Boolean = currentPendingImport === call

    private fun takePendingImport(): RuntimePendingImportSnapshot? {
        val pending = currentPendingImport
        pendingImportOwner = null
        currentPendingImport = null
        return pending
    }

    internal fun enterHostImport(instance: Instance, pending: RuntimePendingImportSnapshot) {
        meter.publish()
        currentPendingImport = pending
        pendingImportOwner = instance
        statusState.value = StoreStatus.InHostImport
    }

    internal suspend fun invokePendingImport(entryCheckpoint: Boolean = false) {
        invokeHostImport(checkNotNull(pendingImportOwner), checkNotNull(currentPendingImport), entryCheckpoint)
    }

    internal fun leaveHostImport() {
        takePendingImport()
        if (!poisoned) statusState.value = StoreStatus.Running
    }

    /** Return true when the dispatcher must suspend or report exhaustion. */
    internal fun pollCheckpoint(beforeInstruction: Boolean): Boolean {
        meter.arrive(beforeInstruction)
        observeCheckpoint()
        // A listener can cancel from inside this poll. The common path samples
        // all control signals once, after any callback and before charging.
        if (controller.signals.pending || meter.exhausted) return true
        meter.renew(beforeInstruction)
        return false
    }

    private fun observeCheckpoint() {
        val listener = config.listener ?: return
        checkPendingCancellation()
        val frame = stack.frames.lastOrNull()
        listener.onCheckpoint(this, frame?.functionIndex, frame?.nextInstructionIndex)
    }

    internal fun checkPendingCancellation() {
        if (controller.signals.pending && config.checkpointMode == CheckpointMode.Enabled) {
            ensureInvocationActive()
        }
    }

    internal fun ensureInvocationActive() {
        job.ensureActive()
        invocationJob?.ensureActive()
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun observeStoreCancellation() {
        job.invokeOnCompletion(
            onCancelling = true,
            invokeImmediately = true,
        ) { failure ->
            if (failure != null) {
                controller.endLifetime()
                // A direct invoke/resume is a child of the embedder, outside
                // store.scope. Wake just its execution job, never the caller.
                invocationJob?.cancel(job.getCancellationException())
            }
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun observeInvocationCancellation(callerJob: Job?) {
        invocationCancellationHandle?.dispose()
        controller.signals.invocationCancelled = false
        invocationJob = callerJob
        invocationCancellationHandle = callerJob?.invokeOnCompletion(
            onCancelling = true,
            invokeImmediately = true,
        ) { failure ->
            if (failure != null) controller.signals.invocationCancelled = true
        }
    }

    private fun clearInvocationCancellation() {
        invocationCancellationHandle?.dispose()
        invocationCancellationHandle = null
        controller.signals.invocationCancelled = false
        invocationJob = null
    }

    internal suspend fun beforeMeteredInstruction(instruction: Instr, forceCheckpoint: Boolean) {
        val cost = checkNotNull(meter.costs).cost(instruction)
        meter.remaining--
        if (!controller.canPayFuel(cost) || forceCheckpoint || meter.remaining <= 0) {
            meter.arrive(beforeInstruction = true)
            observeCheckpoint()
            awaitCheckpoint(beforeInstruction = true, requiredFuel = cost)
        }
        check(controller.tryConsumeFuel(cost)) { "fuel became unavailable during guest execution" }
    }

    internal suspend fun entryCheckpoint() {
        ensureInvocationActive()
        if (config.fuelEnabled || config.listener != null) {
            if (pollCheckpoint(beforeInstruction = false)) awaitCheckpoint(beforeInstruction = false)
        } else if (controller.pausePending) {
            pauseIfRequested()
        }
    }

    /** Cancellation, fuel and pause take priority in that order. The observer has run once. */
    internal suspend fun awaitCheckpoint(beforeInstruction: Boolean, requiredFuel: Long = 0L) {
        ensureInvocationActive()
        if (meter.exhausted || requiredFuel > 0 && !controller.canPayFuel(requiredFuel)) {
            meter.publish()
            exhaustFuel(stack.frames.lastOrNull(), maxOf(1L, requiredFuel))
        }

        // At entry or a backedge, a snapshot will continue *after* this poll.
        // At a pre-instruction poll it must retry the unpaid instruction instead.
        if (!beforeInstruction) meter.renew()
        pauseIfRequested()
        if (beforeInstruction) meter.renew(beforeInstruction = true)
        if (config.listener == null && meter.costs == null) stack.markResumedLoops()
    }

    // The guest already paid for the call. A new pause before replay must
    // preserve its pending arguments, fuel balance and checkpoint countdown.
    internal suspend fun pauseBeforeImportReplay(instance: Instance, pending: RuntimePendingImportSnapshot) {
        if (config.checkpointMode != CheckpointMode.Enabled || !controller.pausePending) return
        enterHostImport(instance, pending)
        observeCheckpoint()
        checkPendingCancellation()
        pauseIfRequested()
    }

    private suspend fun pauseIfRequested() {
        if (!controller.pausePending) return
        meter.publish()
        statusState.value = StoreStatus.Paused
        controller.awaitResume()
        ensureInvocationActive()
        gcHeap.checkBoundary()
        statusState.value = StoreStatus.Running
    }

    private suspend fun exhaustFuel(frame: GuestCallFrame?, requiredFuel: Long) {
        when (config.fuelExhaustionPolicy) {
            FuelExhaustionPolicy.Trap -> throw OutOfFuel(
                frame?.functionIndex,
                frame?.functionName,
                stack.trace(beforeInstruction = true),
            )
            FuelExhaustionPolicy.Suspend -> {
                statusState.value = StoreStatus.WaitingForFuel
                controller.awaitFuel(requiredFuel)
                ensureInvocationActive()
                gcHeap.checkBoundary()
                statusState.value = StoreStatus.Running
            }
        }
    }

    /**
     * Suspend until the store parks at a snapshot-capturable suspension point.
     *
     * Suspension statuses are published before the executing continuation
     * parks and releases the execution gate, so reacting to [status] alone
     * can race [captureSnapshotState] and fail with "store execution has not
     * parked". This primitive returns only once a capturable status
     * ([StoreStatus.Paused], [StoreStatus.WaitingForFuel], or
     * [StoreStatus.InHostImport]) is published and the execution gate has
     * been released.
     *
     * After this returns, a [captureSnapshotState] call cannot fail with
     * "has not parked" unless the guest resumes in between. While the parked
     * host import or pause is still outstanding the guest cannot resume, so
     * awaiting this and then capturing is race-free; once the caller releases
     * the guest (completing the import, [PauseHandle.resume], [addFuel]) the
     * observed capturability is stale.
     *
     * Waits across [StoreStatus.Idle] and [StoreStatus.Running] for the next
     * capturable suspension point; if none is ever reached this suspends
     * until cancelled. Throws [SnapshotStateException] if the store is or
     * becomes [StoreStatus.Poisoned] while waiting.
     */
    public suspend fun awaitSnapshotCapturable() {
        while (true) {
            val observed = statusState.first {
                it == StoreStatus.Poisoned || it.acceptsSnapshotCapture
            }
            if (observed == StoreStatus.Poisoned) {
                throw SnapshotStateException(
                    "store is poisoned and will not park at a snapshot-capturable suspension point",
                )
            }
            val parkedCapturable = executionGate.withParkedExecution {
                statusState.value.acceptsSnapshotCapture
            }
            if (parkedCapturable) return
        }
    }

    /**
     * Copy all state needed by the optional snapshot codec.
     *
     * The state is coherent only at one of the defined suspension points, so
     * calls made while the guest is running or idle are rejected.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun captureSnapshotState(instance: Instance): RuntimeStoreSnapshot =
        captureSnapshotState(instance) { it }

    /**
     * Capture and consume a coherent suspended-state view as one transaction.
     *
     * [capture] runs while interpreter resumption is excluded. Snapshot codecs
     * use this form because GC objects, host references, and registered host
     * participants may need to be traversed before a fully detached byte
     * representation exists.
     *
     * Capture requires the executing continuation to have parked, which
     * happens strictly after the matching [StoreStatus] is published.
     * Cross-thread callers coordinating through [status] must await
     * [awaitSnapshotCapturable] first instead of capturing on the status
     * observation alone.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun <T> captureSnapshotState(
        instance: Instance,
        capture: (RuntimeStoreSnapshot) -> T,
    ): T = captureSnapshotState(instance, beforeCopy = {}, capture = capture)

    /**
     * Run codec limit checks under the same execution gate as the copy.
     * [beforeCopy] may reject an oversized instance without allocating its snapshot.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun <T> captureSnapshotState(
        instance: Instance,
        beforeCopy: () -> Unit,
        capture: (RuntimeStoreSnapshot) -> T,
    ): T = withSnapshotCapture(instance, beforeCopy) {
        capture(copySnapshotState(instance, copyMemories = true))
    }

    /**
     * Encode the entire result under the execution gate. Without external
     * callbacks or imported memory the encoder can copy linear memories
     * straight into its output. In that case the supplied list replaces the
     * memory section of the state and may only be read during [encode].
     *
     * The detached [captureSnapshotState] overloads always copy all memories.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun encodeSnapshotState(
        instance: Instance,
        hooks: HostSnapshotHooks?,
        beforeCopy: () -> Unit,
        encode: (RuntimeStoreSnapshot, List<MemoryInstance>?) -> ByteArray,
    ): ByteArray = withSnapshotCapture(instance, beforeCopy) {
        val direct = hooks == null && !participants.hasState &&
            instance.module.importedMemoryCount == 0
        val state = copySnapshotState(instance, copyMemories = !direct)
        encode(state, if (direct) instance.memories else null)
    }

    private inline fun <T> withSnapshotCapture(
        instance: Instance,
        beforeCopy: () -> Unit,
        capture: () -> T,
    ): T {
        requireOwned(instance)
        if (!executionGate.tryAcquireCapture()) {
            throw SnapshotStateException(
                "store execution has not parked; snapshot capture cannot race a running continuation",
            )
        }
        try {
            if (componentGraph) throw SnapshotStateException("capture the entire component graph")
            val currentStatus = statusState.value
            if (!currentStatus.acceptsSnapshotCapture) {
                throw SnapshotStateException(
                    "store status is $currentStatus; " +
                        "snapshot requires Paused, WaitingForFuel, or a parked host import",
                )
            }
            if (pendingImportOwner != null && pendingImportOwner !== instance) {
                throw SnapshotStateException("the pending host import belongs to another instance")
            }
            if (restoredInstance != null && restoredInstance !== instance) {
                throw SnapshotStateException("the restored execution belongs to another instance")
            }
            beforeCopy()
            capturing = instance
            return capture()
        } finally {
            capturing = null
            executionGate.releaseCapture()
        }
    }

    /** Capture storage and component queues under the same gate as interpreter and host continuations. */
    @InternalKwasmApi
    public suspend fun <T> withComponentCapture(
        instances: List<Instance>,
        capture: (ComponentCapture) -> T,
    ): T = executionGate.withParkedExecution {
        requireComponentGraph(instances)
        if (poisoned || storeCancellationPending || !job.isActive || currentPendingImport != null ||
            guestExecution?.atBoundary == false || running != (guestExecution != null) ||
            stack.frames.isNotEmpty() || hostCalls.busy || hasRestoredExecution
        ) throw SnapshotStateException("component is not at a portable scheduler boundary")
        capturing = instances.firstOrNull()
        try {
            meter.publish()
            capture(ComponentCapture(instances, suspendedGuests.toList(), fuel, meter.remaining))
        } finally {
            capturing = null
        }
    }

    internal fun requireComponentGraph(instances: List<Instance>) {
        if (!componentGraph || instances != ownedInstances || participants.hasState) {
            throw SnapshotStateException("incomplete component graph or unbound host state")
        }
    }

    private fun copySnapshotState(instance: Instance, copyMemories: Boolean): RuntimeStoreSnapshot {
        val hostCall = hostCalls.capture(instance)
        val frameSnapshots = stack.snapshotFrames(instance)
        return RuntimeStoreSnapshot(
            instance = instance.captureRuntimeSnapshot(copyMemories),
            valueStack = stack.values.toList(),
            frames = frameSnapshots,
            pendingImport = currentPendingImport,
            hostCall = hostCall,
            fuel = fuel,
            instructionsUntilCheckpoint = meter.remaining,
        )
    }

    /**
     * Read linear memory and passive data directly from [bytes] for the
     * duration of synchronous restoration. A seekable source passes null. The codec validates segment data
     * against the module and copies linear memory at installation. Views
     * expire on return or failure.
     * Always detach before a host hook or participant could change the input.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun restoreSnapshotBytes(
        bytes: ByteArray?,
        hooks: HostSnapshotHooks?,
        restore: (readMemory: ((Int, Int) -> RuntimeMemorySnapshot)?) -> Instance,
    ): Instance {
        requireRestoreTarget()
        if (bytes == null || hooks != null || participants.hasState) return restore(null)
        val input = RuntimeMemorySnapshot.RestoreInput(bytes)
        return try {
            restore(input::read)
        } finally {
            input.close()
        }
    }

    /**
     * Restore runtime and registered host-participant state as one guarded
     * transaction.
     *
     * Runtime validation and every participant's prepare phase finish before
     * any live state is changed. Host commits run before the infallible runtime
     * installation; a participant that violates its non-throwing commit
     * contract poisons the Store instead of leaving it executable with a
     * partially restored host environment.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun restoreSnapshotState(
        instance: Instance,
        snapshot: RuntimeStoreSnapshot,
        hostSnapshots: List<RuntimeHostSnapshot> = emptyList(),
        hooks: HostSnapshotHooks? = null,
    ) {
        restoreWithHostState(instance, snapshot, hostSnapshots, hooks, freshInstance = false)
    }

    private fun restoreWithHostState(
        instance: Instance,
        snapshot: RuntimeStoreSnapshot,
        hostSnapshots: List<RuntimeHostSnapshot>,
        hooks: HostSnapshotHooks?,
        freshInstance: Boolean,
    ): Unit = storage.duringRestore {
        if (componentGraph) throw SnapshotStateException("restore the entire component graph")
        requireOwned(instance)
        requireRestoreTarget()
        val prepared = prepareExecution(instance, snapshot, freshInstance)
        val hostRestore = prepareHostSnapshotRestore(
            snapshots = hostSnapshots,
            execution = prepared,
            hooks = hooks,
        )
        val expectedFuel = controller.fuelValue()
        // Stale preparation has no live effects. A failing participant poisons
        // the store inside commit, as does a failure after successful commit.
        hostRestore.commit()
        try {
            installRuntimeSnapshot(prepared, expectedFuel)
        } catch (failure: Throwable) {
            poison()
            throw failure
        }
    }

    /**
     * Instantiate a module whose mutable storage is local, then restore it.
     *
     * The snapshot supplies all initial state, so do not allocate temporary
     * guest objects or apply active segments. Imported memories and tables
     * require an explicitly instantiated target with its own storage.
     */
    public fun instantiateAndRestoreSnapshot(
        module: Module,
        imports: ResolvedImports,
        snapshot: RuntimeStoreSnapshot,
    ): Instance {
        requireRestoreTarget()
        if (module.importedMemoryCount != 0 || module.importedTableCount != 0) {
            throw SnapshotStateException(
                "new-instance snapshot restore cannot use imported memories or tables; " +
                    "instantiate explicitly and restore into that instance",
            )
        }
        val instance = Instance.forSnapshot(this, module, imports)
        try {
            restoreWithHostState(
                instance = instance,
                snapshot = snapshot,
                hostSnapshots = emptyList(),
                hooks = null,
                freshInstance = true,
            )
            instance.markImportsBound()
            return instance
        } catch (failure: Throwable) {
            storage.discardFresh(instance)
            ownedInstances.remove(instance)
            stateRevision++
            throw failure
        }
    }

    // Check once before the codec can call external hooks, and again
    // before applying a restore. Callbacks can end the store lifetime.
    private fun requireRestoreTarget() {
        if (storeCancellationPending || !job.isActive) {
            throw SnapshotStateException("cannot restore after the store lifetime has ended")
        }
        val state = statusState.value
        if (running || hostCalls.busy || (state != StoreStatus.Idle && state != StoreStatus.Poisoned)) {
            throw SnapshotStateException(
                "cannot restore while store status is $state; the target store must be Idle or Poisoned",
            )
        }
    }

    private fun installRuntimeSnapshot(
        prepared: PreparedExecution,
        expectedFuel: Long,
    ) {
        requireRestoreTarget()
        val instance = prepared.instance
        val snapshot = prepared.snapshot
        controller.restoreFuel(expectedFuel, snapshot.fuel)
        stack = prepared.install()
        gcHeap.restored()
        currentPendingImport = prepared.pendingImport
        pendingImportOwner = if (currentPendingImport != null) instance else null
        meter.restore(snapshot.instructionsUntilCheckpoint, snapshot.fuel)
        running = false
        restoredInstance = instance
        hostCalls.restored = snapshot.hostCall
        statusState.value = StoreStatus.Paused
        stateRevision++
    }

    private fun requireOwned(instance: Instance) {
        if (instance.store !== this || instance !in ownedInstances) {
            throw SnapshotStateException("instance is not owned by this store")
        }
    }
}

private val StoreStatus.acceptsSnapshotCapture: Boolean
    get() = this == StoreStatus.Paused ||
        this == StoreStatus.WaitingForFuel ||
        this == StoreStatus.InHostImport
