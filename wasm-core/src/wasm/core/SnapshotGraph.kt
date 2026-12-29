package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType

/**
 * Bind detached heap nodes produced by the portable snapshot codec and
 * validate every value reachable through GC objects and exception payloads.
 *
 * This walk is iterative so hostile cyclic/deep graphs cannot consume the
 * host call stack. It mutates only the decoded graph, never live instance
 * state; [Store] still performs its full validation before installation.
 */
internal fun Instance.rebindAndValidateSnapshotGraph(snapshot: RuntimeStoreSnapshot, owners: SnapshotOwners? = null) {
    val queue = SnapshotGraphQueue(this, owners)
    snapshot.instance.tables.forEachIndexed { tableIndex, table ->
        table.values().forEachIndexed { elementIndex, value ->
            queue.add(value) { "table $tableIndex element $elementIndex" }
        }
    }
    snapshot.instance.elementValues.forEach { (index, segment) ->
        segment.values().forEachIndexed { slot, value ->
            queue.add(value) { "element segment $index value $slot" }
        }
    }
    snapshot.instance.globals().forEachIndexed { index, value ->
        queue.add(value) { "global $index" }
    }
    snapshot.valueStack().forEachIndexed { index, value ->
        queue.add(value) { "value stack slot $index" }
    }
    snapshot.frames.forEachIndexed { frameIndex, frame ->
        frame.locals().forEachIndexed { localIndex, value ->
            queue.add(value) { "frame $frameIndex local $localIndex" }
        }
        frame.controls.forEachIndexed { controlIndex, control ->
            control.caughtException?.let { exception ->
                queue.add(Value.Ref.Exn(exception)) {
                    "frame $frameIndex control $controlIndex caught exception"
                }
            }
        }
    }
    snapshot.pendingImport?.arguments()?.forEachIndexed { index, value ->
        queue.add(value) { "pending import argument $index" }
    }

    fun Instance.bind(location: SnapshotGraphQueue.Entry) {
        when (val node = location.node) {
            is GcObject -> {
                val objectValue = node
                val originalOwner = objectValue.owner
                if (originalOwner != null && originalOwner !== gcOwner) {
                    throw SnapshotStateException(
                        "$location belongs to a different instance",
                    )
                }
                objectValue.owner = gcOwner
                when (objectValue) {
                    is StructObject -> {
                        val type = module.types.getOrNull(objectValue.typeIndex)
                            as? StructType
                            ?: throw SnapshotStateException(
                                "$location refers to non-struct type ${objectValue.typeIndex}",
                            )
                        if (objectValue.size != type.fields.size) {
                            throw SnapshotStateException(
                                "$location has ${objectValue.size} fields; " +
                                    "type ${objectValue.typeIndex} has ${type.fields.size}",
                            )
                        }
                        if (!objectValue.hasLayoutOf(type)) {
                            throw SnapshotStateException("$location has an incompatible struct layout")
                        }
                        type.descriptor?.let { descriptor ->
                            val ref = objectValue.descriptor ?: throw SnapshotStateException("$location lacks a descriptor")
                            val expected = RefType(HeapType.Index(descriptor, exact = true), nullable = false)
                            if (!snapshotGraphValueMatches(ref, expected, owners)) {
                                throw SnapshotStateException("$location has an incompatible descriptor")
                            }
                            queue.add(ref, location) { "descriptor" }
                        }
                        for (index in type.layout.referenceIndices) {
                            val raw = objectValue.reference(index)
                            val fieldValue = raw.bindSnapshotFunction(this)
                            if (fieldValue !== raw) objectValue[index] = fieldValue
                            val expected = type.fields[index].storage.snapshotValueType()
                            if (!snapshotGraphValueMatches(fieldValue, expected, owners)) {
                                throw SnapshotStateException(
                                    "$location field $index has ${fieldValue.valueType()}, " +
                                        "expected $expected",
                                )
                            }
                            queue.add(fieldValue, location) { "field $index" }
                        }
                    }
                    is ArrayObject -> {
                        if (objectValue.size > store.config.limits.maxGcArrayElements) {
                            throw SnapshotStateException("$location exceeds the per-array element limit")
                        }
                        val type = module.types.getOrNull(objectValue.typeIndex)
                            as? ArrayType
                            ?: throw SnapshotStateException(
                                "$location refers to non-array type ${objectValue.typeIndex}",
                            )
                        if (objectValue.storage != type.field.storage) {
                            throw SnapshotStateException("$location has incompatible array storage")
                        }
                        if (objectValue.isNumeric) return
                        val expected = type.field.storage.snapshotValueType()
                        for (index in objectValue.indices) {
                            val raw = objectValue.reference(index)
                            val element = raw.bindSnapshotFunction(this)
                            if (element !== raw) objectValue[index] = element
                            if (!snapshotGraphValueMatches(element, expected, owners)) {
                                throw SnapshotStateException(
                                    "$location element $index has ${element.valueType()}, " +
                                        "expected $expected",
                                )
                            }
                            queue.add(element, location) { "element $index" }
                        }
                    }
                }
            }
            is GuestContinuation -> {
                node.bind(this, owners)
                queue.remember(node)
                var index = 0
                node.body?.visitValues { value ->
                    queue.add(value, location) { "continuation slot $index" }
                    index++
                }
            }
            is GuestException -> {
                val exception = node
                val tagIndex = exception.tagIndex
                    ?: tags.indexOfFirst { it === exception.tag }
                if (tagIndex !in tags.indices) {
                    throw SnapshotStateException(
                        "$location refers to unknown exception tag $tagIndex",
                    )
                }
                exception.tag = tags[tagIndex]
                exception.bindSnapshotFunctions(this)
                val expected = exception.tag.type.params
                if (exception.arguments.size != expected.size) {
                    throw SnapshotStateException(
                        "$location has ${exception.arguments.size} exception arguments; " +
                            "tag $tagIndex expects ${expected.size}",
                    )
                }
                exception.arguments.forEachIndexed { index, argument ->
                    if (!snapshotGraphValueMatches(argument, expected[index], owners, exception.tag.typeContext ?: module)) {
                        throw SnapshotStateException(
                            "$location argument $index has ${argument.valueType()}, " +
                                "expected ${expected[index]}",
                        )
                    }
                    queue.add(argument, location) { "argument $index" }
                }
            }
        }
    }
    while (queue.pending.isNotEmpty()) {
        val location = queue.pending.removeFirst()
        (owners?.destination(location.node) ?: this).bind(location)
    }
    // A continuation can reference itself through a local or a heap field.
    // Validate its stack only after all referenced shells have been bound.
    queue.continuations?.forEach { (owners?.destination(it) ?: this).validateContinuation(it) }
}

internal inline fun Instance.validateSnapshotValue(value: Value, location: () -> String) {
    val problem = snapshotValueProblem(value) ?: return
    throw SnapshotStateException("${location()} $problem")
}

private fun Instance.snapshotValueProblem(value: Value): String? = when {
    value is Value.V128 && value.bytes.size != 16 ->
        "has a v128 payload of ${value.bytes.size} bytes; expected 16"
    value is Value.Ref.Func && value.owner != null && value.owner !== this &&
        !((store.componentGraph || store.threadGroup != null) && value.owner.store === store) ->
        "refers to a function in a different instance"
    value is Value.Ref.Func && (value.index < -1 || value.index >= (value.owner ?: this).functionCount) ->
        "refers to function ${value.index}; function count is $functionCount"
    else -> null
}

private fun Instance.snapshotGraphValueMatches(
    value: Value, expected: ValType, owners: SnapshotOwners?, context: Module = module,
): Boolean {
    val referenceType = expected as? RefType
    return if (referenceType == null) {
        value.matches(expected, context)
    } else {
        val reference = value as? Value.Ref ?: return false
        // Graph descriptors are decoded before payloads. Bind a referenced
        // node before checking its nominal/abstract heap type so forward
        // edges and cycles validate independently of traversal order.
        if (reference is Value.Ref.Gc) {
            val objectValue = reference.value
            if (objectValue != null) {
                val heap = (owners?.destination(objectValue) ?: this).gcOwner
                if (objectValue.owner != null && objectValue.owner !== heap) return false
                objectValue.owner = heap
            }
        }
        if (reference is Value.Ref.Cont) reference.value?.let { it.bind(owners?.destination(it) ?: this, owners) }
        reference.matchesReference(referenceType, context)
    }
}

// Queue only the first encounter of each non-null guest object. A linked
// path keeps traversal linear in the number of edges even for a long list.
private class SnapshotGraphQueue(private val instance: Instance, owners: SnapshotOwners?) {
    private val seen = owners?.visited ?: mutableSetOf<GuestHeapNode>()
    val pending = ArrayDeque<Entry>()
    var continuations: MutableList<GuestContinuation>? = null
        private set

    fun remember(node: GuestContinuation) {
        val saved = continuations ?: ArrayList<GuestContinuation>().also { continuations = it }
        saved.add(node)
    }

    class Entry(
        val node: GuestHeapNode,
        private val parent: Entry?,
        private val label: String,
    ) {
        override fun toString(): String {
            val parts = ArrayDeque<String>()
            var current = this
            while (true) {
                val previous = current.parent ?: break
                if (parts.size < 16) parts.addFirst(current.label)
                else if (parts.size == 16) parts.addFirst("…")
                current = previous
            }
            parts.addFirst(current.label)
            return parts.joinToString(" ")
        }
    }

    inline fun add(value: Value, parent: Entry? = null, label: () -> String) {
        instance.validateSnapshotValue(value) {
            if (parent == null) label() else "$parent ${label()}"
        }
        val node = value.heapNode() ?: return
        if (seen.add(node)) enqueue(node, parent, label(), value is Value.Ref.Host)
    }

    private fun enqueue(node: GuestHeapNode, parent: Entry?, label: String, externalized: Boolean) {
        val step = if (externalized) "$label externalized guest reference" else label
        pending.addLast(Entry(node, parent, step))
    }
}

private fun StorageType.snapshotValueType(): ValType = when (this) {
    StorageType.I8, StorageType.I16 -> ValType.I32
    is StorageType.Value -> type
}
