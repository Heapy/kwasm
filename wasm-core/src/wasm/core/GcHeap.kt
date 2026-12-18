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

    internal fun struct(layout: StructLayout): Long = HEADER + 8L * (layout.words + layout.referenceIndices.size)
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
)

/** Count new allocations cheaply. Trace only on pressure, explicit inspection and bounded host ingress. */
internal class GcHeap(private val store: Store) {
    private val limit = store.config.limits.maxGcHeapBytes
    private var upperBound = 0L
    private var allocatedObjects = 0L
    private var allocatedBytes = 0L

    fun reserve(bytes: Long, instance: Instance, constants: List<Value>? = null) {
        if (limit != Long.MAX_VALUE) {
            if (bytes > limit - upperBound) {
                val trace = liveGraph()
                if (constants != null) {
                    // The instance is registered only after its initializers all succeed.
                    trace.instance(instance)
                    trace.values(constants)
                }
                checkLimit(trace.finish(), bytes)
            }
            upperBound += bytes
        }
        allocatedObjects++
        allocatedBytes = if (allocatedBytes > Long.MAX_VALUE - bytes) Long.MAX_VALUE else allocatedBytes + bytes
    }

    /** Hosts can return a previously exported graph or replace imported table/global contents. */
    fun checkBoundary(values: List<Value> = emptyList(), initializing: Instance? = null) {
        if (limit == Long.MAX_VALUE) return
        val trace = liveGraph()
        if (initializing != null) trace.instance(initializing)
        trace.values(values)
        checkLimit(trace.finish(), 0)
    }

    private fun checkLimit(live: Long, requested: Long) {
        upperBound = live
        if (requested > limit - live) {
            throw ExecutionTrap(TrapKind.GC_HEAP_EXHAUSTED, "live $live + requested $requested exceeds $limit bytes")
        }
    }

    /** Check the post-commit graph, excluding the state being replaced. Do not mutate the target. */
    fun validateRestore(target: Instance, snapshot: RuntimeStoreSnapshot) {
        if (limit == Long.MAX_VALUE) return
        val trace = HeapTrace()
        store.visitHeapRoots(trace, replacing = target)
        trace.snapshot(snapshot)
        val live = trace.finish()
        if (live > limit) throw SnapshotStateException("restored guest heap $live exceeds $limit bytes")
    }

    fun stats(): GcHeapStats {
        val trace = liveGraph()
        return GcHeapStats(trace.finish(), trace.arrays, trace.structs, trace.exceptions, allocatedObjects, allocatedBytes)
    }

    private fun liveGraph(): HeapTrace = HeapTrace().also { store.visitHeapRoots(it) }
}

/** Iterative identity traversal. Never inspect an opaque host payload or follow a function owner. */
internal class HeapTrace {
    private val seen = mutableSetOf<Any>()
    private val work = ArrayDeque<Any>()
    var arrays = 0
        private set
    var structs = 0
        private set
    var exceptions = 0
        private set

    fun value(value: Value?) {
        when (value) {
            is Value.Ref.Gc -> value.value?.let { if (seen.add(it)) work.addLast(it) }
            is Value.Ref.Host -> value.externalizedGuestOrNull()?.let { value(it) }
            is Value.Ref.Exn -> exception(value.value)
            else -> Unit
        }
    }

    fun exception(exception: GuestException?) {
        if (exception != null && seen.add(exception)) work.addLast(exception)
    }

    fun values(values: List<Value>) {
        for (v in values) value(v)
    }

    fun instance(instance: Instance, replacing: Instance? = null) {
        // Imported tables and globals can alias the target's storage across instances.
        for (table in instance.tables) {
            if (replacing == null || table !in replacing.tables) table.visitReferences(this)
        }
        for (global in instance.globals) {
            if (replacing == null || global !in replacing.globals) value(global.heapReference)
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
            for (control in frame.controls) exception(control.caughtException)
        }
        state.pendingImport?.let { values(it.arguments()) }
    }

    fun finish(): Long {
        var bytes = 0L
        while (work.isNotEmpty()) {
            when (val node = work.removeLast()) {
                is ArrayObject -> {
                    arrays++
                    val elements = node.elements
                    bytes += GcHeapCost.array(elements.storage, elements.size)
                    if (!elements.isNumeric) for (i in elements.indices) value(elements.reference(i))
                }
                is StructObject -> {
                    structs++
                    val fields = node.fields
                    bytes += GcHeapCost.struct(fields.layout)
                    for (i in fields.layout.referenceIndices) value(fields.reference(i))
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
