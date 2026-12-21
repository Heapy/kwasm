package io.heapy.kwasm.component

import io.heapy.kwasm.Value
import io.heapy.kwasm.snapshot.HostIdentity

internal class ResourceType(val origin: Activation? = null, val destructor: Ref? = null)

internal class GuestResource(val type: ResourceType, val representation: Int) : ComponentResource {
    var dropped = false
        private set

    override suspend fun drop() {
        if (dropped) trap("guest resource already dropped")
        dropped = true
        val owner = checkNotNull(type.origin)
        val dtor = type.destructor ?: return
        val runtime = owner.runtime
        if (runtime.store.poisoned) return
        val args = listOf(Value.I32(representation))
        if (runtime.executing) owner.invoke(dtor, args) else runtime.execute { owner.invoke(dtor, args) }
    }
}

internal open class Handle(
    val value: ComponentResource,
    val type: ResourceType? = null,
    val borrow: CallScope? = null,
) {
    var lenders = 0
    open suspend fun dispose() {
        if (borrow == null) value.drop()
    }
}

/** Resource, subtask, channel and waitable-set indices share one nonzero index space. */
internal class HandleTable(private val runtime: ComponentRuntime) {
    val slots = mutableListOf<Handle?>(null)
    val free = ArrayDeque<Int>()

    fun restore(index: Int, handle: Handle) {
        if (handle.borrow != null || runtime.owners.put(HostIdentity(handle.value), handle) != null) {
            invalidState("duplicate or borrowed resource")
        }
        slots[index] = handle
        if (handle is Waitable) handle.index = index
    }

    fun add(handle: Handle): Int {
        if (free.isEmpty() && slots.size > runtime.limits.maxHandles) trap("component handle limit exceeded")
        if (handle.borrow == null) {
            val key = HostIdentity(handle.value)
            if (runtime.owners.containsKey(key)) trap("resource already has an owner")
            runtime.owners[key] = handle
        }
        val index = free.removeLastOrNull() ?: slots.size.also { slots.add(null) }
        slots[index] = handle
        if (handle is Waitable) handle.index = index
        handle.borrow?.borrowed?.add(index)
        return index
    }

    operator fun get(index: Int): Handle = slots.getOrNull(index) ?: trap("invalid component handle $index")

    fun resource(index: Int, type: ResourceType): Handle = get(index).also {
        if (it.type !== type) trap("wrong resource type for handle $index")
    }

    fun remove(index: Int): Handle {
        val handle = get(index)
        if (handle.lenders > 0) trap("handle $index is still lent")
        slots[index] = null
        free.addLast(index)
        if (handle.borrow == null) runtime.owners.remove(HostIdentity(handle.value))
        else handle.borrow.borrowed.remove(index)
        return handle
    }

    suspend fun close() {
        var failure: Throwable? = null
        for (i in slots.indices.reversed()) {
            val handle = slots[i] ?: continue
            slots[i] = null
            if (handle.borrow == null) runtime.owners.remove(HostIdentity(handle.value))
            try {
                handle.dispose()
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        failure?.let { throw it }
    }
}

/** Lends survive suspension. An incomplete transfer is unwound before the next call. */
internal class CallScope(val frame: Activation) {
    val borrowed = mutableSetOf<Int>()
    private val loans = mutableListOf<Handle>()
    private val pending = mutableListOf<ComponentResource>()
    private val added = mutableListOf<Int>()

    val settled: Boolean get() = borrowed.isEmpty() && loans.isEmpty() && pending.isEmpty() && added.isEmpty()

    fun take(id: Int): ComponentResource = frame.handles.remove(id).value.also { pending.add(it) }

    fun give(handle: Handle): Int {
        val index = try {
            frame.handles.add(handle)
        } catch (failure: Throwable) {
            if (handle.borrow == null) pending.add(handle.value)
            throw failure
        }
        if (handle.borrow == null) added.add(index)
        return index
    }

    fun transfer() {
        pending.clear()
        added.clear()
    }

    fun lift(t: Wire, id: Int): ComponentResource {
        val handle = frame.handles.resource(id, frame.resource(checkNotNull(t.resource)))
        if (t.kind == Kind.BORROW) {
            loans.add(handle)
            handle.lenders++
            return handle.value
        }
        if (handle.borrow != null) trap("cannot take ownership of a borrowed handle")
        return take(id)
    }

    fun lower(t: Wire, value: ComponentResource): Int {
        val type = frame.resource(checkNotNull(t.resource))
        if (value is GuestResource && (value.type !== type || value.dropped)) trap("invalid guest resource")
        if (type.origin != null && value !is GuestResource) trap("expected guest resource")
        if (t.kind == Kind.BORROW && type.origin === frame) return (value as GuestResource).representation
        return give(Handle(value, type, if (t.kind == Kind.BORROW) this else null))
    }

    suspend fun finish(success: Boolean) {
        loans.forEach { it.lenders-- }
        loans.clear()
        val escaped = borrowed.isNotEmpty()
        while (borrowed.isNotEmpty()) frame.handles.remove(borrowed.first())
        if (success && !escaped) {
            transfer()
            return
        }
        for (id in added) pending.add(frame.handles.remove(id).value)
        // The rejected argument may alias one of the handles just rolled back.
        val resources = pending.distinctBy(::HostIdentity)
        transfer()
        var failure: Throwable? = if (success) ComponentTrap("borrowed handle escaped its call") else null
        for (value in resources) {
            if (HostIdentity(value) in frame.runtime.owners) continue
            try {
                value.drop()
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        failure?.let { throw it }
    }
}

internal suspend fun Activation.resourceOp(op: Builtin, index: Int): List<Value> {
    val type = resource(checkNotNull(op.resource))
    return when (op.op) {
        2 -> {
            val id = handles.add(Handle(GuestResource(type, index), type))
            listOf(Value.I32(id))
        }
        3 -> {
            if (!mayLeave) trap("resource.drop during canonical transfer")
            handles.resource(index, type)
            handles.remove(index).dispose()
            emptyList()
        }
        4 -> {
            val value = handles.resource(index, type).value as GuestResource
            listOf(Value.I32(value.representation))
        }
        else -> error("invalid resource operation")
    }
}
