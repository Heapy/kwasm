package io.heapy.kwasm

import io.heapy.kwasm.binary.ContType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module

internal fun Module.continuationType(index: Int): FuncType =
    functionTypeByTypeIndex((types[index] as ContType).functionType)

/** A linear capability. All aliases observe the same consumption, including after restore. */
@ExperimentalKwasmApi
public class GuestContinuation internal constructor(
    internal var owner: Instance?,
    public val typeIndex: Int,
    internal var body: ContinuationBody?,
) : GuestHeapNode() {
    private var decoded: RuntimeContinuationSnapshot? = null

    @InternalKwasmApi
    public constructor(typeIndex: Int) : this(null, typeIndex, null)

    @InternalKwasmApi
    public fun restore(snapshot: RuntimeContinuationSnapshot) {
        check(owner == null && decoded == null)
        decoded = snapshot
    }

    @InternalKwasmApi
    public fun snapshot(instance: Instance, owners: SnapshotOwners? = null): RuntimeContinuationSnapshot {
        if (owner !== instance) throw SnapshotStateException("continuation belongs to a different instance")
        val data = body ?: return RuntimeContinuationSnapshot(null, emptyList(), emptyList(), emptyList())
        val members = if (data.frames.all { it.instance === instance }) null else {
            if (owners == null) throw SnapshotStateException("continuation spans an instance outside the snapshot")
            IntArray(data.frames.size) { owners.index(data.frames[it].instance) }
        }
        val frames = snapshotFrames(data.frames.size, data.frames::get) { start, count ->
            data.locals.subList(start, start + count)
        }
        return RuntimeContinuationSnapshot(data.entry, data.bound, data.values, frames, members)
    }

    internal fun bind(instance: Instance, owners: SnapshotOwners?) {
        if (owner != null && owner !== instance || instance.module.types.getOrNull(typeIndex) !is ContType) {
            throw SnapshotStateException("invalid continuation owner or type $typeIndex")
        }
        owner = instance
        val saved = decoded ?: return
        val members = saved.frameMembers?.let { indices ->
            if (owners == null || indices.size != saved.frames.size || indices.isEmpty()) {
                throw SnapshotStateException("invalid continuation frame owners")
            }
            indices.map(owners::member)
        }
        val frames = instance.prepareFrames(saved.frames, saved.values.size, members)
        if (saved.entry != null || frames.isNotEmpty()) {
            body = ContinuationBody(
                entry = saved.entry?.bindSnapshotFunction(instance) as Value.Ref.Func?,
                frames = frames.map { it.guest },
                locals = frames.flatMap { it.locals },
                values = saved.values.map { it.bindSnapshotFunction(instance) },
                bound = saved.bound.map { it.bindSnapshotFunction(instance) },
            )
        } else if (saved.bound.isNotEmpty() || saved.values.isNotEmpty()) {
            throw SnapshotStateException("consumed continuation still has operands")
        }
        decoded = null
    }

    @InternalKwasmApi
    public val suspendedFrameCount: Int get() = body?.frames?.size ?: decoded?.frames?.size ?: 0

    public val consumed: Boolean get() = decoded == null && body == null
    override val size: Int get() = body?.size ?: decoded?.size ?: 0

    override fun get(index: Int): Value {
        var offset = index
        body?.visitValues { if (offset-- == 0) return it }
        decoded?.visitValues { if (offset-- == 0) return it }
        throw IndexOutOfBoundsException(index.toString())
    }

    internal fun heapBytes(): Long = body?.heapBytes() ?: GcHeapCost.continuation(0, 0, 0)

    internal fun consume(): ContinuationBody {
        val saved = body ?: throw ExecutionTrap(TrapKind.CONTINUATION_CONSUMED)
        body = null
        return saved
    }
}

/** Frame and control bases are relative to the segment. Only the owner may attach its frames. */
internal class ContinuationBody(
    val entry: Value.Ref.Func? = null,
    val frames: List<GuestCallFrame> = emptyList(),
    val locals: List<Value> = emptyList(),
    val values: List<Value> = emptyList(),
    var bound: List<Value> = emptyList(),
) {
    val size: Int get() {
        var count = 0
        visitValues { count++ }
        return count
    }

    fun heapBytes(): Long = GcHeapCost.continuation(
        bound.size.toLong() + values.size + locals.size + if (entry == null) 0 else 1,
        frames.size,
        frames.sumOf { it.controls.size.toLong() },
    )

    inline fun visitValues(visit: (Value) -> Unit) {
        entry?.let(visit)
        bound.forEach(visit)
        values.forEach(visit)
        locals.forEach(visit)
        for (frame in frames) {
            for (i in 0 until frame.controls.size) {
                val caught = frame.controls[i].caughtException
                if (caught != null) visit(Value.Ref.Exn(caught))
            }
        }
    }
}
