package io.heapy.kwasm

/**
 * One graph-wide identity space. The instance that first reaches a node may be
 * a caller, importer or alias with a different type numbering from its allocator.
 * This index only lives for the duration of a capture or restore.
 */
@InternalKwasmApi
public class SnapshotOwners(instances: List<Instance>) {
    private val members = instances.toList()
    private val byInstance = members.withIndex().associate { it.value to it.index }
    private val byHeap = members.associateBy { it.gcOwner }
    private val tags by lazy(LazyThreadSafetyMode.NONE) {
        buildMap {
            for (member in members.asReversed()) {
                for (i in member.tags.indices.reversed()) put(member.tags[i], member to i)
            }
        }
    }
    private val decoded = mutableMapOf<GuestHeapNode, Instance>()
    internal val visited = mutableSetOf<GuestHeapNode>()

    internal fun requireMembers(graph: List<Instance>) {
        if (members != graph) throw SnapshotStateException("different snapshot graph")
    }

    public fun index(instance: Instance): Int = byInstance[instance]
        ?: throw SnapshotStateException("instance outside the snapshot graph")

    internal fun member(index: Int): Instance = members.getOrNull(index)
        ?: throw SnapshotStateException("unknown snapshot member $index")

    public fun source(node: GuestHeapNode): Instance = when (node) {
        is GcObject -> node.owner?.let(byHeap::get)
        is GuestContinuation -> node.owner?.takeIf { it in byInstance }
        is GuestException -> tags[node.tag]?.first
    } ?: throw SnapshotStateException("heap node outside the snapshot graph")

    public fun tagIndex(exception: GuestException): Int {
        val canonical = tags[exception.tag] ?: throw SnapshotStateException("tag outside the snapshot graph")
        val thrown = exception.tagIndex
        if (thrown != null && thrown != canonical.second && members.none {
                it.tags.getOrNull(thrown) === exception.tag
            }
        ) throw SnapshotStateException("exception index disagrees with all bindings of its tag")
        return canonical.second
    }

    public fun record(node: GuestHeapNode, member: Instance) {
        check(member in byInstance && decoded.put(node, member) == null)
    }

    internal fun destination(node: GuestHeapNode): Instance = decoded[node]
        ?: throw SnapshotStateException("missing heap node owner")
}
