package io.heapy.kwasm.snapshot

import io.heapy.kwasm.*

/** Object ids persist across a member's storage and all of its suspended Core stacks. */
internal class ComponentHeap(val instances: List<Instance>, val owners: Map<Instance, Int>) {
    val encoded = mutableMapOf<GuestHeapNode, Int>()
    val decoded = mutableListOf<GuestHeapNode>()
}

/** One bounded session per component graph. The ordinary Core format keeps its single-owner checks. */
@InternalKwasmApi
public class ComponentCodec(
    private val instances: List<Instance>,
    store: Store,
    limits: SnapshotLimits,
) {
    private val owners = instances.withIndex().associate { it.value to it.index }
    private val heaps = instances.map { ComponentHeap(instances, owners) }
    private var remaining = limits

    init {
        KwasmSnapshot.requireSnapshotConfiguration(store)
    }

    /** Check the large sections before the store copies any linear memory. */
    public fun checkStorage(index: Int) {
        SnapshotBinary.checkInstanceLimits(instances[index], remaining, local = true)
    }

    public fun encode(index: Int, state: RuntimeStoreSnapshot): ByteArray {
        val instance = instances[index]
        val heap = heaps[index]
        val first = heap.encoded.size
        val bytes = SnapshotBinary.encode(
            instance, instance.store, state, null, remaining, preCapturedHostStates = emptyList(), component = heap,
        )
        account(state, heap.encoded.size - first, heap.encoded.keys.asSequence().drop(first))
        return bytes
    }

    public fun decode(index: Int, bytes: ByteArray): RuntimeStoreSnapshot {
        val instance = instances[index]
        val heap = heaps[index]
        val first = heap.decoded.size
        val state = SnapshotBinary.decode(
            SnapshotSource(bytes), null, remaining, module = instance.module, aliases = instance.imports.aliases,
            storage = instance.store.snapshotStorageAllowance(instance), component = heap,
        ) { header, config, hosts ->
            if (hosts != 0) throw SnapshotFormatException("unexpected host state inside component member")
            KwasmSnapshot.verifyCompatibility(header, config, instance.module, instance.store)
        }.state
        account(state, heap.decoded.size - first, heap.decoded.asSequence().drop(first))
        return state
    }

    private fun account(state: RuntimeStoreSnapshot, objects: Int, nodes: Sequence<GuestHeapNode>) {
        val storage = state.instance
        remaining = with(remaining) {
            copy(
                maxMemories = maxMemories - storage.memories.size,
                maxTotalMemoryBytes = maxTotalMemoryBytes - storage.memories.sumOf { it.byteSize },
                maxTables = maxTables - storage.tables.size,
                maxTableElements = maxTableElements - storage.tables.sumOf { it.size },
                maxGlobals = maxGlobals - storage.globals().size,
                maxValues = maxValues - state.valueStack().size,
                maxFrames = maxFrames - state.frames.size,
                maxHeapObjects = maxHeapObjects - objects,
                maxHeapValues = maxHeapValues - nodes.sumOf { it.size },
            )
        }
    }
}
