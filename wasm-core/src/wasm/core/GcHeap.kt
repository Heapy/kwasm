package io.heapy.kwasm

import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructLayout
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.slotKind

/**
 * Deterministic guest charges, independent of host headers, pointer compression and GC timing.
 * Include an object charge even for empty arrays and structs.
 */
@InternalKwasmApi
public object GcHeapCost {
    private const val HEADER = 16L

    public fun array(storage: StorageType, size: Int): Long = HEADER + size.toLong() * storage.slotKind().width
    public fun struct(type: StructType): Long = struct(type.layout)
    public fun exception(arguments: Int): Long = HEADER + arguments * 16L
    public fun continuation(slots: Long, frames: Int, controls: Long): Long =
        HEADER + slots * 16L + frames * 32L + controls * 32L

    internal fun struct(layout: StructLayout): Long = HEADER + 8L * (layout.words + layout.referenceCount)
}

/**
 * Guest objects reachable from this store at inspection time. Allocation counters measure
 * cumulative guest execution and initialization work, excluding objects imported or restored.
 */
@ExperimentalKwasmApi
public data class GcHeapStats(
    public val liveBytes: Long,
    public val arrays: Int,
    public val structs: Int,
    public val exceptions: Int,
    public val allocatedObjects: Long,
    public val allocatedBytes: Long,
    public val continuations: Int = 0,
)

/** Cumulative work enforcing a finite WasmGC quota. Excludes inspection and snapshot validation. */
@ExperimentalKwasmApi
public data class GcTraceStats(
    public val boundaryChecks: Long,
    public val boundaryTraces: Long,
    public val pressureTraces: Long,
    public val visitedNodes: Long,
)

/** A detached invalidation bit. Neither a shared global nor an escaped node can retain its store. */
internal class HeapGuard {
    var valid = false

    /** Same-store guest instructions move only previously charged values. Host writes have no origin. */
    fun writtenBy(origin: GcOwner?) {
        if (this !== origin?.guard) valid = false
    }
}

/** Count new allocations cheaply. Trace only on pressure, explicit inspection and bounded host ingress. */
internal class GcHeap(private val store: Store) {
    private val limit = store.config.limits.maxGcHeapBytes
    val guard = if (limit == Long.MAX_VALUE) null else HeapGuard()
    private var initializer: ConstExprEvaluator? = null
    private var upperBound = 0L
    private var allocatedObjects = 0L
    private var allocatedBytes = 0L
    private var boundaryChecks = 0L
    private var boundaryTraces = 0L
    private var pressureTraces = 0L
    private var visitedNodes = 0L

    fun traceStats(): GcTraceStats = GcTraceStats(boundaryChecks, boundaryTraces, pressureTraces, visitedNodes)

    /** Allocation listeners may instantiate another guest before the outer one is registered. */
    inline fun initialize(instance: Instance, evaluate: (ConstExprEvaluator) -> Unit) {
        val current = ConstExprEvaluator(instance, initializer)
        initializer = current
        try {
            checkBoundary()
            evaluate(current)
        } finally {
            initializer = current.parent
        }
    }

    fun reserve(bytes: Long) {
        if (guard != null) {
            if (bytes > limit - upperBound) {
                guard.valid = false
                pressureTraces++
                checkLimit(liveGraph(), bytes)
            }
            upperBound += bytes
        }
        allocatedObjects++
        allocatedBytes = if (allocatedBytes > Long.MAX_VALUE - bytes) Long.MAX_VALUE else allocatedBytes + bytes
    }

    /** Hosts can return a previously exported graph or replace imported table/global contents. */
    fun checkBoundary(values: List<Value> = emptyList()) {
        val guard = guard ?: return
        boundaryChecks++
        // Dropped edges can only decrease reachability. New guest allocations are already
        // charged by reserve. Any untracked graph or incoming heap reference needs a walk.
        if (initializer == null && guard.valid && values.none { it.heapNode() != null }) return
        guard.valid = false
        boundaryTraces++
        val trace = liveGraph(guard)
        trace.values(values)
        checkLimit(trace, 0)
        guard.valid = initializer == null && trace.tracked
    }

    private fun checkLimit(trace: HeapTrace, requested: Long) {
        val live = trace.finish()
        visitedNodes += trace.arrays.toLong() + trace.structs + trace.exceptions + trace.continuations
        upperBound = live
        if (requested > limit - live) {
            throw ExecutionTrap(TrapKind.GC_HEAP_EXHAUSTED, "live $live + requested $requested exceeds $limit bytes")
        }
    }

    /** Check the post-commit graph, excluding the state being replaced. Do not mutate the target. */
    fun validateRestore(target: Instance, snapshot: RuntimeStoreSnapshot) {
        if (limit == Long.MAX_VALUE) return
        val trace = liveGraph(replacing = target)
        trace.snapshot(snapshot)
        val live = trace.finish()
        if (live > limit) throw SnapshotStateException("restored guest heap $live exceeds $limit bytes")
    }

    /** A nested restore can return to an initializer before the next invocation checks its roots. */
    fun restored() {
        guard?.valid = false
        upperBound = limit
    }

    fun stats(): GcHeapStats {
        val trace = liveGraph()
        return GcHeapStats(trace.finish(), trace.arrays, trace.structs, trace.exceptions, allocatedObjects, allocatedBytes, trace.continuations)
    }

    private fun liveGraph(guard: HeapGuard? = null, replacing: Instance? = null): HeapTrace =
        HeapTrace(guard).also { store.visitHeapRoots(it, replacing, initializer) }
}

/** Iterative identity traversal. Never inspect an opaque host payload or follow a function owner. */
internal class HeapTrace(private val guard: HeapGuard? = null) {
    private val seen = mutableSetOf<GuestHeapNode>()
    private val work = ArrayDeque<GuestHeapNode>()
    var tracked = true
        private set
    var arrays = 0
        private set
    var structs = 0
        private set
    var continuations = 0
        private set
    var exceptions = 0
        private set

    fun value(value: Value?) = enqueue(value.heapNode())

    fun enqueue(node: GuestHeapNode?) {
        if (node != null && seen.add(node)) work.addLast(node)
    }

    fun values(values: List<Value>) {
        for (v in values) value(v)
    }

    fun instance(
        instance: Instance,
        replacedTables: Set<TableInstance>? = null,
        replacedGlobals: Set<GlobalInstance>? = null,
    ) {
        for (table in instance.tables) {
            if (replacedTables == null || table !in replacedTables) table.visitReferences(this)
        }
        for (global in instance.globals) {
            val ref = global.heapReference ?: continue
            if (replacedGlobals != null && global in replacedGlobals) continue
            if (guard != null && global.heapGuard !== guard) tracked = false
            value(ref)
        }
        for (segment in instance.elementSegments) for (ref in segment) value(ref)
    }

    fun snapshot(state: RuntimeStoreSnapshot) {
        for (table in state.instance.tables) values(table.values())
        for (segment in state.instance.elementValues.values) values(segment.values())
        values(state.instance.globals())
        values(state.valueStack())
        for (frame in state.frames) {
            values(frame.locals())
            for (control in frame.controls) enqueue(control.caughtException)
        }
        state.pendingImport?.let { values(it.arguments()) }
    }

    fun finish(): Long {
        var bytes = 0L
        while (work.isNotEmpty()) {
            when (val node = work.removeLast()) {
                is ArrayObject -> {
                    arrays++
                    bytes += GcHeapCost.array(node.storage, node.size)
                    if (!node.isNumeric) {
                        if (guard != null && node.owner?.guard !== guard) tracked = false
                        for (i in node.indices) value(node.reference(i))
                    }
                }
                is StructObject -> {
                    structs++
                    bytes += GcHeapCost.struct(node.layout)
                    if (guard != null && node.layout.referenceIndices.isNotEmpty() && node.owner?.guard !== guard) {
                        tracked = false
                    }
                    if (node.layout.hasDescriptor) value(node.descriptor)
                    for (i in node.layout.referenceIndices) value(node.reference(i))
                }
                is GuestContinuation -> {
                    continuations++
                    bytes += node.heapBytes()
                    node.body?.visitValues(::value)
                }
                is GuestException -> {
                    exceptions++
                    bytes += GcHeapCost.exception(node.arguments.size)
                    values(node.arguments)
                }
            }
        }
        return bytes
    }
}
