package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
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
    /** Fuel remaining, including the burn of a slice that is still in flight. */
    public val fuel: Long
        get() =
            if (budgetFuelEnabled) {
                (controller.fuelValue() - pendingFuelBurn()).coerceAtLeast(0)
            } else {
                controller.fuelValue()
            }
    public val poisoned: Boolean get() = statusState.value == StoreStatus.Poisoned
    public val status: StateFlow<StoreStatus> get() = statusState.asStateFlow()
    /** A detached view. Editing a vector in it must not change a pending replay. */
    public val pendingImport: PendingImport?
        get() = currentPendingImport?.let { PendingImport(it.functionIndex, it.arguments()) }
    public val hasRestoredExecution: Boolean get() = restoredInstance != null
    /** When present, only the matching adapter can finish the restored call. */
    public val restoredHostProtocol: String? get() = hostCalls.restored?.participantId

    private val statusState = MutableStateFlow(StoreStatus.Idle)
    internal val gcHeap = GcHeap(this)
    internal val storage = StorageBudget(config.limits)
    private val ownedInstances = mutableListOf<Instance>()
    private val hostSnapshotParticipants = mutableListOf<RegisteredHostSnapshotParticipant>()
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
    internal val invocationCancellationPending: Boolean get() = controller.signals.invocationCancelled
    private var restoredInstance: Instance? = null
    private var snapshotCaptureActive: Boolean = false
    private var stateRevision: Long = 0

    internal val code = ExecutionCode()
    internal val stack = ExecutionStack(config.limits, code)
    internal var instructionsUntilCheckpoint: Int = config.checkpointInterval

    /**
     * `SUSP-1` fuel accounting: instead of a second per-instruction counter,
     * fuel rides the checkpoint countdown. A checkpoint reserves a slice of at
     * most [StoreConfig.checkpointInterval] instructions, capped by the fuel
     * that is actually left; the countdown meters that slice at no extra cost,
     * and the next checkpoint settles what was burned. The cap is what keeps
     * the accounting exact: the final slice ends on precisely the instruction
     * that cannot pay.
     */
    internal val budgetFuelEnabled: Boolean =
        config.fuelEnabled && config.instructionCosts == null
    private var fuelSliceSize: Int = config.checkpointInterval
    private var unsettledFuelBurn: Long = 0

    /**
     * True while the countdown has already been decremented for an instruction
     * that has not executed yet. Such an instruction must stay unpaid: a
     * snapshot taken here resumes by re-executing it, so charging it now would
     * bill it twice. The next slice reserves one instruction for it instead.
     */
    private var fuelPendingCharge: Boolean = false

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
        check(!running) { "store is already executing and is confined to one coroutine at a time" }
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

    /** Live linear pages, table slots and table capacity, counted once per physical resource. */
    public fun storageStats(): StorageStats = inspectParked { storage.stats() }

    @InternalKwasmApi
    public fun snapshotStorageAllowance(replacing: Instance?): StorageAllowance {
        if (replacing != null) requireOwned(replacing)
        return storage.available(replacing)
    }

    /** Dispatch plans and primitive payload sizes in this store, excluding object headers and maps. */
    public fun codeCacheStats(): CodeCacheStats = inspectParked { code.stats() }

    private inline fun <T> inspectParked(block: () -> T): T {
        check(executionGate.tryAcquireCapture()) { "guest execution must be parked before inspection" }
        try {
            return block()
        } finally {
            executionGate.releaseCapture()
        }
    }

    internal fun visitHeapRoots(trace: HeapTrace, replacing: Instance? = null) {
        for (instance in ownedInstances) {
            if (instance !== replacing) trace.instance(instance, replacing)
        }
        if (replacing != null) return
        stack.visitReferences(trace)
        currentPendingImport?.let { trace.values(it.arguments()) }
    }

    internal fun register(instance: Instance) {
        storage.attach(instance)
        ownedInstances.add(instance)
        stateRevision++
    }

    /**
     * Register host-owned state that must be captured with this store.
     *
     * Registering the same participant instance more than once is harmless;
     * replacing an identifier with a different owner is rejected.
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
        val id = participant.id
        require(id.isNotBlank()) { "host snapshot participant id must not be blank" }
        require('\u0000' !in id) {
            "host snapshot participant id must not contain NUL"
        }
        val existing = hostSnapshotParticipants.firstOrNull {
            it.participant.id == id && it.instance === instance
        }
        if (existing != null && existing.participant !== participant) {
            throw SnapshotStateException(
                "host snapshot participant '$id' is already registered by a different owner" +
                    if (instance == null) "" else " for this instance",
            )
        }
        if (existing == null) {
            hostSnapshotParticipants += RegisteredHostSnapshotParticipant(
                participant = participant,
                instance = instance,
            )
            stateRevision++
        }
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
        val applicable = hostSnapshotParticipants.filter {
            it.participant.id == id &&
                (it.instance === instance || (instance != null && it.instance == null))
        }
        if (applicable.size > 1) {
            throw SnapshotStateException(
                "multiple host snapshot participants '$id' apply to this instance",
            )
        }
        return applicable.singleOrNull()?.participant
    }

    /**
     * Capture every registered host participant in stable identifier order.
     *
     * The runtime state must already have passed [captureSnapshotState], which
     * establishes that the store is at a defined suspension point.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun captureHostSnapshotState(
        hooks: HostSnapshotHooks?,
    ): List<RuntimeHostSnapshot> =
        captureHostSnapshotStateForInstance(instance = null, hooks = hooks)

    /**
     * Capture registered host state for the exact [instance] being
     * snapshotted.
     *
     * Instance-scoped participants receive this ownership context; legacy
     * store-scoped participants continue to use their context-free callback.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun captureHostSnapshotState(
        instance: Instance,
        hooks: HostSnapshotHooks?,
    ): List<RuntimeHostSnapshot> {
        requireOwned(instance)
        return captureHostSnapshotStateForInstance(instance = instance, hooks = hooks)
    }

    /** Let the codec check the directory before callbacks and each length before copying. */
    @io.heapy.kwasm.InternalKwasmApi
    public fun captureCheckedHostSnapshotState(
        instance: Instance,
        hooks: HostSnapshotHooks?,
        beforeCapture: (List<String>) -> Unit,
        beforeCopy: (String, Int) -> Unit,
    ): List<RuntimeHostSnapshot> {
        requireOwned(instance)
        return captureHostSnapshotStateForInstance(instance, hooks, beforeCapture, beforeCopy)
    }

    private fun captureHostSnapshotStateForInstance(
        instance: Instance?,
        hooks: HostSnapshotHooks?,
        beforeCapture: ((List<String>) -> Unit)? = null,
        beforeCopy: ((String, Int) -> Unit)? = null,
    ): List<RuntimeHostSnapshot> {
        if (!snapshotCaptureActive) {
            throw SnapshotStateException(
                "host snapshot state can be captured only inside captureSnapshotState",
            )
        }
        val applicable = applicableHostSnapshotParticipants(instance)
        requireUniqueHostParticipantIds(applicable)
        val ordered = applicable.map { it.participant.id to it.participant }.sortedBy { it.first }
        beforeCapture?.invoke(ordered.map { it.first })
        return ordered.map { (id, participant) ->
            val payload =
                if (participant is InstanceScopedHostSnapshotParticipant) {
                    val scopedInstance = instance
                        ?: throw SnapshotStateException(
                            "host snapshot participant '$id' requires an " +
                                "instance-scoped capture",
                        )
                    participant.capture(scopedInstance, hooks)
                } else {
                    participant.capture(hooks)
                }
            beforeCopy?.invoke(id, payload.size)
            RuntimeHostSnapshot(id, payload)
        }
    }

    /**
     * Resolve and validate all decoded host state before any live state is
     * mutated. Commit after runtime validation and before runtime installation.
     * Each prepared result is single-use, including when a callback throws.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun prepareHostSnapshotRestore(
        snapshots: List<RuntimeHostSnapshot>,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore =
        prepareHostSnapshotRestoreForInstance(
            snapshots = snapshots,
            instance = null,
            hooks = hooks,
        )

    /**
     * Prepare registered host state for the exact restored [instance].
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun prepareHostSnapshotRestore(
        snapshots: List<RuntimeHostSnapshot>,
        instance: Instance,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore {
        requireOwned(instance)
        return prepareHostSnapshotRestoreForInstance(
            snapshots = snapshots,
            instance = instance,
            hooks = hooks,
        )
    }

    private fun prepareHostSnapshotRestoreForInstance(
        snapshots: List<RuntimeHostSnapshot>,
        instance: Instance?,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore {
        requireRestoreTarget()
        val preparedRevision = stateRevision
        val storageRevision = storage.revision
        val controlsUnchanged = controller.prepareRestoreGuard()
        val snapshotIds = snapshots.map(RuntimeHostSnapshot::participantId)
        if (snapshotIds.size != snapshotIds.toSet().size) {
            throw SnapshotStateException("snapshot contains duplicate host participant identifiers")
        }
        val applicable = applicableHostSnapshotParticipants(instance)
        requireUniqueHostParticipantIds(applicable)
        val participantsById = applicable.associateBy { it.participant.id }
        val registeredIds = participantsById.keys
        val missing = snapshotIds.filterNot(registeredIds::contains)
        val absentFromSnapshot = registeredIds.filterNot(snapshotIds::contains)
        if (missing.isNotEmpty() || absentFromSnapshot.isNotEmpty()) {
            throw SnapshotStateException(
                buildString {
                    append("host snapshot participants do not match the target store")
                    if (missing.isNotEmpty()) {
                        append("; unavailable in target: ")
                        append(missing.sorted().joinToString())
                    }
                    if (absentFromSnapshot.isNotEmpty()) {
                        append("; absent from snapshot: ")
                        append(absentFromSnapshot.sorted().joinToString())
                    }
                },
            )
        }
        val prepared = snapshots
            .sortedBy(RuntimeHostSnapshot::participantId)
            .map { snapshot ->
                requireRestoreTarget()
                val participant =
                    participantsById.getValue(snapshot.participantId).participant
                if (participant is InstanceScopedHostSnapshotParticipant) {
                    val scopedInstance = instance
                        ?: throw SnapshotStateException(
                            "host snapshot participant '${snapshot.participantId}' " +
                                "requires an instance-scoped restore",
                        )
                    participant.prepareRestore(
                        snapshot.payload(),
                        scopedInstance,
                        hooks,
                    )
                } else {
                    participant.prepareRestore(snapshot.payload(), hooks)
                }
            }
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

    internal fun beginInvocation(callerJob: Job?) {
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
        fuelPendingCharge = false
        if (budgetFuelEnabled) {
            takeFuelSlice()
        } else {
            instructionsUntilCheckpoint = config.checkpointInterval
        }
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
        running = true
        observeInvocationCancellation(callerJob)
        restoredInstance = null
        statusState.value = StoreStatus.Running
        stateRevision++
        return takePendingImport()
    }

    internal fun finishInvocation() {
        if (budgetFuelEnabled) flushFuelBurn()
        takePendingImport()
        stack.clear()
        running = false
        clearInvocationCancellation()
        restoredInstance = null
        if (!poisoned) statusState.value = StoreStatus.Idle
        stateRevision++
    }

    internal fun poison() {
        if (budgetFuelEnabled) flushFuelBurn()
        statusState.value = StoreStatus.Poisoned
        running = false
        takePendingImport()
        stack.clear()
        clearInvocationCancellation()
        restoredInstance = null
        stateRevision++
    }

    private fun takePendingImport(): RuntimePendingImportSnapshot? {
        val pending = currentPendingImport
        pendingImportOwner = null
        currentPendingImport = null
        return pending
    }

    internal fun enterHostImport(instance: Instance, pending: RuntimePendingImportSnapshot) {
        currentPendingImport = pending
        pendingImportOwner = instance
        statusState.value = StoreStatus.InHostImport
    }

    internal fun leaveHostImport() {
        takePendingImport()
        if (!poisoned) statusState.value = StoreStatus.Running
    }

    /** Instructions burned but not yet published to the shared counter. */
    private fun pendingFuelBurn(): Long =
        unsettledFuelBurn + (fuelSliceSize - instructionsUntilCheckpoint.coerceAtLeast(0))

    /**
     * Closes the finished slice and reports whether the guest can no longer pay
     * for the instruction it is about to execute. Repeated calls are
     * idempotent, so the fast and slow checkpoint paths may both invoke it.
     */
    internal fun settleFuelRequiresSlowPath(pendingInstruction: Boolean): Boolean {
        val remaining = instructionsUntilCheckpoint
        unsettledFuelBurn += fuelSliceSize - remaining
        if (pendingInstruction && !fuelPendingCharge) {
            unsettledFuelBurn--
            fuelPendingCharge = true
        }
        val normalized = remaining.coerceAtLeast(0)
        instructionsUntilCheckpoint = normalized
        fuelSliceSize = normalized
        return controller.fuelValue() - unsettledFuelBurn <= 0
    }

    /**
     * Reserves the next slice, never more than the fuel that is left. An
     * instruction carried in unpaid takes the first unit of the new slice.
     */
    internal fun takeFuelSlice() {
        val available = (controller.fuelValue() - unsettledFuelBurn).coerceAtLeast(0)
        fuelSliceSize = minOf(config.checkpointInterval.toLong(), available).toInt()
        instructionsUntilCheckpoint =
            if (fuelPendingCharge) fuelSliceSize - 1 else fuelSliceSize
        fuelPendingCharge = false
    }

    /** Publishes the pending burn so cross-thread readers observe exact fuel. */
    private fun flushFuelBurn() {
        settleFuelRequiresSlowPath(pendingInstruction = false)
        if (unsettledFuelBurn > 0) {
            controller.consumeFuel(unsettledFuelBurn)
            unsettledFuelBurn = 0
        }
    }

    /**
     * Hot path selected once per invocation whenever no cost table is set.
     *
     * Keep this to the specified countdown decrement and branch; in
     * particular it performs no config/fuel load per guest instruction. With
     * fuel enabled the same countdown also meters the reserved slice.
     */
    internal fun beforeUnmeteredInstructionRequiresSlowCheckpoint(
        forceCheckpoint: Boolean = false,
    ): Boolean {
        instructionsUntilCheckpoint--
        if (!forceCheckpoint && instructionsUntilCheckpoint > 0) return false
        return checkpointRequiresSlowCheckpoint(pendingInstruction = true)
    }

    /**
     * Completes the common no-pause checkpoint path synchronously. Returning
     * true delegates the uncommon suspending pause path to [checkpoint].
     */
    internal fun checkpointRequiresSlowCheckpoint(pendingInstruction: Boolean): Boolean {
        if (storeCancellationPending) job.ensureActive()
        if (invocationCancellationPending) invocationJob?.ensureActive()
        config.listener?.let { listener ->
            val frame = stack.frames.lastOrNull()
            listener.onCheckpoint(
                this,
                frame?.functionIndex,
                frame?.currentInstructionIndex,
            )
        }
        if (budgetFuelEnabled && settleFuelRequiresSlowPath(pendingInstruction)) return true
        if (controller.hasPauseRequest()) return true
        if (budgetFuelEnabled) {
            takeFuelSlice()
        } else {
            instructionsUntilCheckpoint = config.checkpointInterval
        }
        return false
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

    internal suspend fun beforeMeteredInstruction(
        instruction: Instr,
        forceCheckpoint: Boolean = false,
    ) {
        val cost = config.instructionCosts?.cost(instruction) ?: 1L
        instructionsUntilCheckpoint--
        val needsFuel = !controller.canPayFuel(cost)
        if (needsFuel || forceCheckpoint || instructionsUntilCheckpoint <= 0) {
            checkpoint(handleFuel = needsFuel, requiredFuel = cost)
        }
        check(controller.tryConsumeFuel(cost)) {
            "fuel became unavailable while the store was coroutine-confined"
        }
    }

    /**
     * A fresh, unmetered invocation already has a full countdown. Check
     * cancellation without allocating a suspending checkpoint continuation
     * unless an observer, a pause request or fuel needs the full path.
     */
    internal suspend fun entryCheckpoint() {
        if (config.fuelEnabled || config.listener != null) return checkpoint(handleFuel = false)
        ensureInvocationActive()
        if (controller.hasPauseRequest()) pauseIfRequested()
    }

    internal suspend fun checkpoint(
        handleFuel: Boolean,
        requiredFuel: Long = 1L,
        listenerAlreadyNotified: Boolean = false,
        pendingInstruction: Boolean = false,
    ) {
        ensureInvocationActive()
        val frame = stack.frames.lastOrNull()
        if (!listenerAlreadyNotified) {
            config.listener?.onCheckpoint(
                this,
                frame?.functionIndex,
                frame?.currentInstructionIndex,
            )
        }

        if (budgetFuelEnabled) {
            if (settleFuelRequiresSlowPath(pendingInstruction)) {
                flushFuelBurn()
                exhaustFuel(frame, 1L)
            }
        } else if (handleFuel) {
            exhaustFuel(frame, requiredFuel)
        }

        pauseIfRequested()
        if (budgetFuelEnabled) {
            takeFuelSlice()
        } else {
            instructionsUntilCheckpoint = config.checkpointInterval
        }
    }

    // The guest already paid for the call. A new pause before replay must
    // preserve its pending arguments, fuel balance and checkpoint countdown.
    internal suspend fun pauseBeforeImportReplay(instance: Instance, pending: RuntimePendingImportSnapshot) {
        if (config.checkpointMode != CheckpointMode.Enabled || !controller.hasPauseRequest()) return
        enterHostImport(instance, pending)
        val frame = stack.frames.lastOrNull()
        config.listener?.onCheckpoint(this, frame?.functionIndex, frame?.currentInstructionIndex)
        pauseIfRequested()
    }

    private suspend fun pauseIfRequested() {
        if (!controller.hasPauseRequest()) return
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
                stack.trace(),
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
        val direct = hooks == null && hostSnapshotParticipants.isEmpty() &&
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
            snapshotCaptureActive = true
            return capture()
        } finally {
            snapshotCaptureActive = false
            executionGate.releaseCapture()
        }
    }

    private fun framesSpanOtherInstance(instance: Instance): Boolean {
        for (index in 0 until stack.frames.size) {
            if (stack.frames[index].instance !== instance) return true
        }
        return false
    }

    private fun copySnapshotState(instance: Instance, copyMemories: Boolean): RuntimeStoreSnapshot {
        val hostCall = hostCalls.capture(instance)
        if (framesSpanOtherInstance(instance)) {
            throw SnapshotStateException(
                "the suspended frame stack spans an instance not being snapshotted",
            )
        }

        val frameSnapshots = ArrayList<RuntimeFrameSnapshot>(stack.frames.size)
        for (frameIndex in 0 until stack.frames.size) {
            val frame = stack.frames[frameIndex]
            val function = instance.module.functions.getOrNull(
                frame.functionIndex - instance.imports.functions.size,
            ) ?: throw SnapshotStateException(
                "frame function ${frame.functionIndex} is not a local function in the snapshotted instance",
            )
            val controlSnapshots = ArrayList<RuntimeControlSnapshot>(frame.controls.size)
            val route = RuntimeBodyPathBuilder()
            for (controlIndex in 0 until frame.controls.size) {
                val control = frame.controls[controlIndex]
                controlSnapshots.add(
                    RuntimeControlSnapshot(
                        kind = control.kind.toRuntimeKind(),
                        bodyPath = if (controlIndex == 0) {
                            if (function.body !== control.body) {
                                throw SnapshotStateException("unknown root body in function ${frame.functionIndex}")
                            }
                            emptyList()
                        } else {
                            route.append(snapshotBodyStep(frame.controls[controlIndex - 1], control))
                        },
                        pc = control.pc,
                        stackBase = control.stackBase,
                        parameterCount = control.parameterCount,
                        resultCount = control.resultCount,
                        labelArity = control.labelArity,
                        caughtException = control.caughtException,
                    ),
                )
            }
            frameSnapshots.add(
                RuntimeFrameSnapshot(
                    functionIndex = frame.functionIndex,
                    locals = stack.locals.toList(frame.localsBase, frame.localCount),
                    stackBase = frame.stackBase,
                    controls = controlSnapshots,
                ),
            )
        }
        return RuntimeStoreSnapshot(
            instance = instance.captureRuntimeSnapshot(copyMemories),
            valueStack = stack.values.toList(),
            frames = frameSnapshots,
            pendingImport = currentPendingImport,
            hostCall = hostCall,
            fuel = fuel,
            instructionsUntilCheckpoint = instructionsUntilCheckpoint,
        )
    }

    /**
     * Install a decoded snapshot after validating the complete state graph.
     *
     * Validation precedes every mutation so a rejected hostile snapshot leaves
     * the target instance and store unchanged.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun restoreSnapshotState(instance: Instance, snapshot: RuntimeStoreSnapshot) {
        storage.duringRestore {
            val expectedFuel = controller.fuelValue()
            val controls = validateSnapshotForRestore(instance, snapshot)
            installRuntimeSnapshot(instance, snapshot, controls, expectedFuel)
        }
    }

    /**
     * Read linear memory and passive data directly from [bytes] for the
     * duration of synchronous restoration. The codec validates segment data
     * against the module and copies linear memory at installation. Views
     * expire on return or failure.
     * Always detach before a host hook or participant could change the input.
     */
    @io.heapy.kwasm.InternalKwasmApi
    public fun restoreSnapshotBytes(
        bytes: ByteArray,
        hooks: HostSnapshotHooks?,
        restore: (readMemory: ((Int, Int) -> RuntimeMemorySnapshot)?) -> Instance,
    ): Instance {
        requireRestoreTarget()
        if (hooks != null || hostSnapshotParticipants.isNotEmpty()) return restore(null)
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
        hostSnapshots: List<RuntimeHostSnapshot>,
        hooks: HostSnapshotHooks?,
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
        val controls = validateSnapshotForRestore(instance, snapshot)
        val hostRestore = prepareHostSnapshotRestore(
            snapshots = hostSnapshots,
            instance = instance,
            hooks = hooks,
        )
        val expectedFuel = controller.fuelValue()
        // Stale preparation has no live effects. A failing participant poisons
        // the store inside commit, as does a failure after successful commit.
        hostRestore.commit()
        try {
            installRuntimeSnapshot(instance, snapshot, controls, expectedFuel, freshInstance)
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

    private fun validateSnapshotForRestore(
        instance: Instance,
        snapshot: RuntimeStoreSnapshot,
    ): List<RuntimeObjectStack<GuestControlFrame>> {
        requireOwned(instance)
        requireRestoreTarget()
        instance.imports.aliases.requireMatch(snapshot.instance.aliases)
        storage.validateRestore(instance, snapshot.instance)
        instance.rebindAndValidateSnapshotGraph(snapshot)
        gcHeap.validateRestore(instance, snapshot)
        return validateRuntimeSnapshot(instance, snapshot)
    }

    private fun installRuntimeSnapshot(
        instance: Instance,
        snapshot: RuntimeStoreSnapshot,
        controls: List<RuntimeObjectStack<GuestControlFrame>>,
        expectedFuel: Long,
        freshInstance: Boolean = false,
    ) {
        requireRestoreTarget()
        controller.restoreFuel(expectedFuel, snapshot.fuel)
        instance.restoreRuntimeSnapshot(snapshot.instance, freshInstance)
        stack.clear()
        snapshot.valueStack(instance).forEach(stack.values::addLast)
        snapshot.frames.forEachIndexed { index, frameSnapshot ->
            val type = instance.functionType(frameSnapshot.functionIndex)
            val scopes = controls[index]
            for (depth in 0 until scopes.size) scopes[depth].bodyPlan = code.planFor(scopes[depth].body)
            val locals = frameSnapshot.locals(instance)
            val localsBase = stack.locals.size
            locals.forEach(stack.locals::addLast)
            stack.frames.addLast(
                GuestCallFrame(
                    instance = instance,
                    functionIndex = frameSnapshot.functionIndex,
                    functionName = instance.module.nameSection
                        ?.functionNames
                        ?.get(frameSnapshot.functionIndex),
                    type = type,
                    localsBase = localsBase,
                    localCount = locals.size,
                    stackBase = frameSnapshot.stackBase,
                    controls = scopes,
                ),
            )
        }
        pendingImportOwner = if (snapshot.pendingImport == null) null else instance
        currentPendingImport = snapshot.pendingImport?.let {
            RuntimePendingImportSnapshot(it.functionIndex, it.arguments(instance))
        }
        unsettledFuelBurn = 0
        fuelPendingCharge = false
        instructionsUntilCheckpoint =
            if (budgetFuelEnabled) {
                minOf(snapshot.instructionsUntilCheckpoint.toLong(), snapshot.fuel).toInt()
            } else {
                snapshot.instructionsUntilCheckpoint
            }
        fuelSliceSize = instructionsUntilCheckpoint
        running = false
        restoredInstance = instance
        hostCalls.restored = snapshot.hostCall
        statusState.value = StoreStatus.Paused
        stateRevision++
    }

    private fun validateRuntimeSnapshot(
        instance: Instance,
        snapshot: RuntimeStoreSnapshot,
    ): List<RuntimeObjectStack<GuestControlFrame>> {
        if (snapshot.fuel < 0) {
            throw SnapshotStateException("fuel is negative")
        }
        if (
            snapshot.instructionsUntilCheckpoint < 0 ||
            snapshot.instructionsUntilCheckpoint > config.checkpointInterval
        ) {
            throw SnapshotStateException(
                "checkpoint countdown ${snapshot.instructionsUntilCheckpoint} is outside " +
                    "0..${config.checkpointInterval}",
            )
        }
        if (snapshot.hostCall != null && snapshot.frames.isEmpty() && snapshot.pendingImport == null) {
            throw SnapshotStateException("a host call needs a suspended guest dispatch")
        }
        val values = snapshot.valueStack(instance)
        if (values.size > config.limits.maxValueStackSlots) {
            throw SnapshotStateException(
                "value stack has ${values.size} slots; limit is ${config.limits.maxValueStackSlots}",
            )
        }
        values.forEachIndexed { index, value ->
            instance.validateSnapshotValue(value) { "value stack slot $index" }
        }
        if (snapshot.frames.size > config.limits.maxFrames) {
            throw SnapshotStateException(
                "frame stack has ${snapshot.frames.size} frames; limit is ${config.limits.maxFrames}",
            )
        }
        val controls = ArrayList<RuntimeObjectStack<GuestControlFrame>>(snapshot.frames.size)
        var remainingLocals = config.limits.maxLocalStackSlots
        snapshot.frames.forEachIndexed { frameIndex, frame ->
            if (frame.localCount > remainingLocals) {
                throw SnapshotStateException("local stack exceeds limit ${config.limits.maxLocalStackSlots}")
            }
            remainingLocals -= frame.localCount
            val localFunctionIndex = frame.functionIndex - instance.imports.functions.size
            val function = instance.module.functions.getOrNull(localFunctionIndex)
                ?: throw SnapshotStateException(
                    "frame $frameIndex refers to non-local function ${frame.functionIndex}",
                )
            if (frame.stackBase !in 0..values.size) {
                throw SnapshotStateException(
                    "frame $frameIndex stack base ${frame.stackBase} is outside 0..${values.size}",
                )
            }
            controls.add(prepareSnapshotControls(frame, frameIndex, function.body, values.size))
        }
        snapshot.pendingImport?.let { pending ->
            if (pending.functionIndex !in instance.imports.functions.indices) {
                throw SnapshotStateException(
                    "pending import function ${pending.functionIndex} is not an imported function",
                )
            }
            if (instance.guestTarget(pending.functionIndex) != null) {
                throw SnapshotStateException("pending import function ${pending.functionIndex} is a guest alias")
            }
            val arguments = pending.arguments(instance)
            val type = instance.functionType(pending.functionIndex)
            if (arguments.size != type.params.size) {
                throw SnapshotStateException(
                    "pending import has ${arguments.size} arguments; expected ${type.params.size}",
                )
            }
            arguments.forEachIndexed { index, value ->
                if (!value.matches(type.params[index], instance.module)) {
                    throw SnapshotStateException(
                        "pending import argument $index has ${value.valueType()}, expected ${type.params[index]}",
                    )
                }
                instance.validateSnapshotValue(value) { "pending import argument $index" }
            }
        }
        instance.validateSnapshotOperands(snapshot, values, controls)
        instance.validateRuntimeSnapshot(snapshot.instance)
        return controls
    }

    private fun applicableHostSnapshotParticipants(
        instance: Instance?,
    ): List<RegisteredHostSnapshotParticipant> =
        hostSnapshotParticipants.filter { registration ->
            if (instance == null) {
                registration.instance == null
            } else {
                registration.instance == null || registration.instance === instance
            }
        }

    private fun requireUniqueHostParticipantIds(
        participants: List<RegisteredHostSnapshotParticipant>,
    ) {
        val duplicate = participants
            .groupBy { it.participant.id }
            .entries
            .firstOrNull { it.value.size > 1 }
            ?.key
        if (duplicate != null) {
            throw SnapshotStateException(
                "multiple host snapshot participants '$duplicate' apply to this instance",
            )
        }
    }

    private fun requireOwned(instance: Instance) {
        if (instance.store !== this || instance !in ownedInstances) {
            throw SnapshotStateException("instance is not owned by this store")
        }
    }

    private data class RegisteredHostSnapshotParticipant(
        val participant: HostSnapshotParticipant,
        val instance: Instance?,
    )
}

private val StoreStatus.acceptsSnapshotCapture: Boolean
    get() = this == StoreStatus.Paused ||
        this == StoreStatus.WaitingForFuel ||
        this == StoreStatus.InHostImport

internal fun ControlKind.toRuntimeKind(): RuntimeControlKind = when (this) {
    ControlKind.Function -> RuntimeControlKind.Function
    ControlKind.Block -> RuntimeControlKind.Block
    ControlKind.Loop -> RuntimeControlKind.Loop
    ControlKind.If -> RuntimeControlKind.If
    ControlKind.TryTable -> RuntimeControlKind.TryTable
    ControlKind.LegacyTry -> RuntimeControlKind.LegacyTry
}
