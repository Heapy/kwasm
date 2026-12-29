package io.heapy.kwasm.snapshot

import io.heapy.kwasm.*

/** Storage, guest stacks and completed tasks share one encounter order. */
internal class ComponentHeap(val instances: List<Instance>) {
    val owners = SnapshotOwners(instances)
    val encoded = mutableMapOf<GuestHeapNode, Int>()
    val nodes = mutableListOf<GuestHeapNode>()
}

/** One bounded session per component graph. The ordinary Core format keeps its single-owner checks. */
@InternalKwasmApi
public class ComponentCodec(
    private val instances: List<Instance>,
    store: Store,
    limits: SnapshotLimits,
) {
    private val heap = ComponentHeap(instances)
    public val owners: SnapshotOwners get() = heap.owners
    private var remaining = limits

    init {
        KwasmSnapshot.requireSnapshotConfiguration(store)
    }

    /** Check the large sections before the store copies any linear memory. */
    public fun checkStorage(index: Int, storage: GraphStorage? = null) {
        SnapshotBinary.checkInstanceLimits(instances[index], remaining, local = true, storage = storage)
    }

    public fun encode(index: Int, state: RuntimeStoreSnapshot): ByteArray {
        val instance = instances[index]
        val first = heap.nodes.size
        val bytes = SnapshotBinary.encode(
            instance, instance.store, state, null, remaining, preCapturedHostStates = emptyList(), component = heap,
        )
        account(state, first)
        return bytes
    }

    public fun decode(index: Int, bytes: ByteArray): RuntimeStoreSnapshot {
        val instance = instances[index]
        val first = heap.nodes.size
        val state = SnapshotBinary.decode(
            SnapshotSource(bytes), null, remaining, module = instance.module, aliases = instance.imports.aliases,
            storage = instance.store.snapshotStorageAllowance(instance), component = heap,
        ) { header, config, hosts ->
            if (hosts != 0) throw SnapshotFormatException("unexpected host state inside component member")
            KwasmSnapshot.verifyCompatibility(header, config, instance.module, instance.store)
        }.state
        account(state, first)
        return state
    }

    private fun account(state: RuntimeStoreSnapshot, first: Int) {
        val nodes = heap.nodes.subList(first, heap.nodes.size)
        val storage = state.instance
        remaining = with(remaining) {
            copy(
                maxMemories = maxMemories - storage.memories.size,
                maxTotalMemoryBytes = maxTotalMemoryBytes - storage.memories.sumOf { it.byteSize },
                maxTables = maxTables - storage.tables.size,
                maxTableElements = maxTableElements - storage.tables.sumOf { it.size },
                maxGlobals = maxGlobals - storage.globals().size,
                maxValues = maxValues - state.valueStack().size,
                maxFrames = maxFrames - state.frames.size - nodes.sumOf { (it as? GuestContinuation)?.suspendedFrameCount ?: 0 },
                maxHeapObjects = maxHeapObjects - nodes.size,
                maxHeapValues = maxHeapValues - nodes.sumOf { it.size + if (it is StructObject && it.hasDescriptor) 1 else 0 },
            )
        }
    }
}
