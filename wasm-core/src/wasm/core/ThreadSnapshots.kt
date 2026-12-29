package io.heapy.kwasm

import io.heapy.kwasm.binary.AtomicKind
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.valueTypeSubtypeAcross

internal class ReturnedThread(val instance: Instance, val index: Int, val values: List<Value>)

@InternalKwasmApi
public enum class ThreadPhase { Ready, Waiting, Returned }

@InternalKwasmApi
public class ThreadSegment(public val owner: Int, public val state: RuntimeStoreSnapshot)

@InternalKwasmApi
public class ThreadState(
    public val id: Int,
    public val owner: Int,
    public val entry: Int,
    public val phase: ThreadPhase,
    public val budget: Int,
    public val segments: List<ThreadSegment>,
    public val memory: Int = -1,
    public val address: Long = 0,
    public val remainingNanos: Long = -1,
)

/** A borrowed view under the Store gate. Large buffers are copied only after the codec checks its limits. */
@InternalKwasmApi
public class ThreadCapture internal constructor(
    public val members: List<Instance>,
    public val nextId: Int,
    public val fuel: Long,
    public val countdown: Int,
    public val threads: List<ThreadState>,
) {
    public val storage: List<GraphStorage> = GraphStorage.owners(members)

    public fun member(index: Int): RuntimeStoreSnapshot = RuntimeStoreSnapshot(
        members[index].captureRuntimeSnapshot(copyMemories = true, storage = storage[index]),
        emptyList(), emptyList(), null, fuel, countdown,
    )
}

internal fun Instance.stackState(
    stack: ExecutionStack?,
    values: List<Value>,
    pending: RuntimePendingImportSnapshot? = null,
    frames: List<RuntimeFrameSnapshot> = stack?.snapshotFrames(this).orEmpty(),
): RuntimeStoreSnapshot = RuntimeStoreSnapshot(
    RuntimeInstanceSnapshot(
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList<RuntimeMemorySnapshot>(),
        emptyMap(), imports.aliases,
    ),
    values, frames, pending, store.fuel, store.meter.remaining,
)

/** Each contiguous part uses its own module's type space, code paths and heap numbering. */
internal fun ExecutionStack.threadSegments(owners: Map<Instance, Int>): List<ThreadSegment> = buildList {
    var first = 0
    while (first < frames.size) {
        val instance = frames[first].instance
        val base = frames[first].stackBase
        var end = first + 1
        while (end < frames.size && frames[end].instance === instance) end++
        val limit = if (end < frames.size) frames[end].stackBase else values.size
        val state = instance.stackState(
            this@threadSegments, values.toList(base, limit - base),
            frames = snapshotFrames(instance, first, end, base),
        )
        add(ThreadSegment(owners.getValue(instance), state))
        first = end
    }
}

private fun invalid(reason: String): Nothing = throw SnapshotStateException("invalid thread snapshot: $reason")

private fun ThreadState.validateWait(instance: Instance, stack: ExecutionStack): AtomicWait {
    val control = stack.frames.last().controls.last()
    val instruction = control.body.getOrNull(control.pc - 1) as? Instr.Atomic ?: invalid("no wait at saved PC")
    val width = instruction.operation.bytes
    if (instruction.operation.kind != AtomicKind.WAIT ||
        stack.values.size == 0 || stack.values.last() != Value.I32(0)
    ) invalid("wait result or instruction")
    val target = instance.memories.getOrNull(memory) ?: invalid("unknown wait memory")
    if (target !== instance.memories[instruction.memoryIndex] || !target.shared ||
        address < 0 || address % width != 0L || address.toULong() < instruction.offset ||
        target.indexType == IndexType.I32 && (address.toULong() - instruction.offset) > UInt.MAX_VALUE.toULong() ||
        remainingNanos < -1L || remainingNanos == 0L
    ) invalid("wait target or deadline")
    return AtomicWait(target, address, remainingNanos, width)
}

private fun ThreadState.restoreStack(root: Instance, graph: List<Instance>, owners: SnapshotOwners): ExecutionStack {
    val returned = phase == ThreadPhase.Returned
    if (segments.isEmpty() || returned && (segments.size != 1 || segments.first().owner != owner)) {
        invalid("empty stack or invalid result owner")
    }
    val limits = root.store.config.limits
    var locals = limits.maxLocalStackSlots
    var frames = limits.maxFrames
    var values = limits.maxValueStackSlots
    for (part in segments) {
        val state = part.state
        if (state.frames.isEmpty() != returned) invalid("missing or unexpected frames")
        frames -= state.frames.size
        values -= state.valueStack().size
        if (frames < 0 || values < 0) invalid("thread stack limit")
        for (frame in state.frames) {
            locals -= frame.localCount
            if (locals < 0) invalid("thread local limit")
        }
    }

    // Work from the live callee outwards. A caller has already consumed its
    // arguments, so check the missing results against the actual callee type.
    val parts = ArrayDeque<ExecutionStack>()
    var child: GuestCallFrame? = null
    for (part in segments.asReversed()) {
        val instance = graph.getOrNull(part.owner) ?: invalid("unknown frame owner")
        if (child?.instance === instance) invalid("redundant stack boundary")
        val prepared = prepareExecution(
            instance, part.state, true, SnapshotPart.Stack,
            returnedFrom = if (returned) entry else null, continuedBy = child, owners = owners,
        )
        val stack = prepared.install()
        if (!returned) child = stack.frames[0]
        parts.addFirst(stack)
    }
    val stack = parts.removeFirst()
    if (!returned) {
        val frame = stack.frames[0]
        val expected = root.functionType(entry).results
        val actual = frame.type.results
        if (actual.size != expected.size || actual.indices.any {
                !valueTypeSubtypeAcross(frame.instance.module, actual[it], root.module, expected[it])
            }
        ) invalid("entry result type")
    }
    for (part in parts) {
        val base = stack.values.size
        val localBase = stack.locals.size
        for (i in 0 until part.frames.size) {
            val frame = part.frames[i]
            frame.stackBase += base
            frame.localsBase += localBase
            for (j in 0 until frame.controls.size) frame.controls[j].stackBase += base
            stack.frames.addLast(frame)
        }
        part.values.toList().forEach(stack.values::addLast)
        part.locals.toList().forEach(stack.locals::addLast)
    }
    return stack
}

/** Called only with a newly linked private Store. All checks precede storage installation. */
@InternalKwasmApi
public fun GuestThreads.restoreState(
    members: List<RuntimeStoreSnapshot>,
    threads: List<ThreadState>,
    nextId: Int,
    fuel: Long,
    countdown: Int,
    owners: SnapshotOwners,
): Unit = store.storage.duringRestore {
    val graph = instances
    owners.requireMembers(graph)
    if (graph.size != members.size || graph.isEmpty() || store.status.value != StoreStatus.Idle ||
        store.poisoned || !store.job.isActive || nextId <= 0 || threads.size > maxThreads ||
        fuel < 0 || countdown !in 0..store.config.checkpointInterval
    ) invalid("graph size or scheduling policy")
    val storage = GraphStorage.owners(graph)
    val ids = mutableSetOf<Int>()
    val bytes = mutableMapOf<MemoryInstance, Long>()
    var available = store.config.limits.maxMemoryBytes
    var slots = store.config.limits.maxTableElements
    val expectedFuel = store.controller.fuelValue()
    val trace = HeapTrace()
    fun checkState(saved: RuntimeStoreSnapshot) {
        if (saved.fuel != fuel || saved.instructionsUntilCheckpoint != countdown ||
            saved.hostCall != null || saved.pendingImport != null
        ) invalid("inconsistent store or host execution state")
        trace.snapshot(saved)
    }
    val prepared = members.mapIndexed { index, saved ->
        checkState(saved)
        if (saved.frames.isNotEmpty() || saved.valueStack().isNotEmpty()) invalid("storage with active frames")
        val owner = storage[index]
        if (saved.instance.memories.size != owner.memories.size) invalid("memory count")
        saved.instance.memories.forEachIndexed { memory, data ->
            if (data.byteSize > available) invalid("store memory limit")
            available -= data.byteSize
            bytes[owner.memories[memory]] = data.byteSize
        }
        for (table in saved.instance.tables) {
            if (table.size.toLong() > slots) invalid("table limit")
            slots -= table.size
        }
        prepareExecution(graph[index], saved, true, SnapshotPart.Member, bindings = owner, owners = owners)
    }
    var previous = ThreadPhase.Ready
    val tasks = threads.map { task ->
        task.segments.forEach { checkState(it.state) }
        val instance = graph.getOrNull(task.owner) ?: invalid("unknown owner")
        if (task.id !in 1 until nextId || !ids.add(task.id) || task.phase.ordinal < previous.ordinal ||
            task.entry !in instance.module.importedFunctionCount until instance.functionCount ||
            task.budget !in 1..quantum
        ) invalid("thread id, order, entry or quantum")
        if (task.phase != ThreadPhase.Ready && task.budget != quantum) invalid("partly spent parked turn")
        previous = task.phase
        val stack = task.restoreStack(instance, graph, owners)
        val wait = if (task.phase == ThreadPhase.Waiting) {
            task.validateWait(stack.frames.last().instance, stack).also {
                if (it.address > bytes.getValue(it.memory) - it.width) invalid("out of bounds wait")
            }
        } else null
        ThreadTask(task.id, instance, task.entry, stack, task.budget, wait, task.remainingNanos)
    }
    if (trace.finish() > store.config.limits.maxGcHeapBytes) invalid("heap limit")
    install(tasks, nextId)
    store.controller.restoreFuel(expectedFuel, fuel)
    prepared.forEach { it.install() }
    graph.forEach { it.markImportsBound() }
    store.gcHeap.restored()
    store.meter.restore(countdown, fuel)
}
