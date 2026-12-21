package io.heapy.kwasm

/** A graph member contributes only its own storage. Detached stacks share the same graph codec. */
@InternalKwasmApi
public class ComponentCapture internal constructor(
    private val instances: List<Instance>,
    public val suspended: List<GuestSuspended>,
    public val fuel: Long,
    public val countdown: Int,
) {
    public fun storage(index: Int): RuntimeStoreSnapshot = RuntimeStoreSnapshot(
        instances[index].captureRuntimeSnapshot(copyMemories = true, local = true),
        emptyList(), emptyList(), null, fuel, countdown,
    )

    public fun stack(index: Int): RuntimeStoreSnapshot {
        val guest = suspended[index]
        val stack = guest.state.stack
        return RuntimeStoreSnapshot(
            RuntimeInstanceSnapshot(
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList<RuntimeMemorySnapshot>(),
                emptyMap(), guest.owner.imports.aliases,
            ),
            stack.values.toList(), stack.snapshotFrames(guest.owner), guest.pending, fuel, countdown,
        )
    }
}

@InternalKwasmApi
public class ComponentStack(
    public val address: GuestFunctionAddress,
    public val owner: Instance,
    public val state: RuntimeStoreSnapshot,
)

/** Only called on a newly allocated graph. Validate all roots together before installing any storage. */
@InternalKwasmApi
public fun Store.restoreComponent(
    instances: List<Instance>,
    members: List<RuntimeStoreSnapshot>,
    stacks: List<ComponentStack>,
    fuel: Long,
    countdown: Int,
    resume: Boolean,
): List<GuestSuspended> = storage.duringRestore {
    requireComponentGraph(instances)
    if (poisoned || status.value != StoreStatus.Idle || suspendedGuests.isNotEmpty() || !job.isActive ||
        members.size != instances.size || fuel < 0 || countdown !in 0..config.checkpointInterval ||
        !resume && stacks.isNotEmpty()
    ) throw SnapshotStateException("invalid component restore target or execution state")
    val expectedFuel = controller.fuelValue()
    val trace = HeapTrace()
    var pages = minOf(config.limits.maxMemoryPages, MemoryInstance.MAX_PAGES)
    var elements = config.limits.maxTableElements
    fun prepare(instance: Instance, state: RuntimeStoreSnapshot, part: SnapshotPart): PreparedExecution {
        if (state.hostCall != null || state.fuel != fuel || state.instructionsUntilCheckpoint != countdown) {
            throw SnapshotStateException("inconsistent component member execution state")
        }
        trace.snapshot(state)
        return prepareExecution(instance, state, freshInstance = true, part)
    }
    val prepared = members.mapIndexed { index, state ->
        if (state.pendingImport != null || state.frames.isNotEmpty() || state.valueStack().isNotEmpty()) {
            throw SnapshotStateException("unexpected execution in component storage")
        }
        for (memory in state.instance.memories) {
            pages -= memory.byteSize / MemoryInstance.PAGE_SIZE
            if (pages < 0) throw SnapshotStateException("component exceeds store memory limit")
        }
        for (table in state.instance.tables) {
            elements -= table.size
            if (elements < 0) throw SnapshotStateException("component exceeds store table limit")
        }
        prepare(instances[index], state, SnapshotPart.Member)
    }
    val suspended = stacks.map {
        if (it.owner !in instances || it.address.instance !in instances || it.state.pendingImport == null) {
            throw SnapshotStateException("unbound suspended component call")
        }
        prepare(it.owner, it.state, SnapshotPart.Stack)
    }
    if (trace.finish() > config.limits.maxGcHeapBytes) throw SnapshotStateException("component exceeds store heap limit")
    controller.restoreFuel(expectedFuel, fuel)
    prepared.forEach { it.install() }
    instances.forEach { it.markImportsBound() }
    gcHeap.restored()
    meter.restore(countdown, fuel)
    componentResume = resume
    suspended.mapIndexed { index, execution ->
        val state = Store.ParkedStack(execution.install(), execution.pendingImport, execution.instance, StoreStatus.InHostImport)
        GuestSuspended(stacks[index].address, state).also { suspendedGuests.add(it) }
    }
}
