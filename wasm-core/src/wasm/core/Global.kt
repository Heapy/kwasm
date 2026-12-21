package io.heapy.kwasm

import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.valueTypeSubtypeAcross
import io.heapy.kwasm.binary.valueTypesEquivalent

/**
 * A typed global. Numeric and nullable globals start at their Wasm default.
 * A non-nullable reference needs an explicit value before it can be read or imported.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class GlobalInstance(
    public val type: GlobalType,
    internal val typeContext: Module? = null,
) {
    internal var heapGuard: HeapGuard? = null
    private var stored: Value? =
        if ((type.type as? RefType)?.nullable == false) null else zeroOf(type.type, typeContext)
    private var initialized = false

    init {
        val heap = (type.type as? RefType)?.heap
        require(heap !is HeapType.Index || typeContext?.types?.getOrNull(heap.value) != null) {
            "a global with concrete type ${type.type} requires its defining module and type"
        }
    }

    internal val heapReference: Value.Ref? get() = stored as? Value.Ref

    public val value: Value
        get() = checkNotNull(stored) { "global ${type.type} has not been initialized" }.copyVector()

    public fun set(v: Value): Unit = set(v, null)

    internal fun set(v: Value, origin: GcOwner?) {
        require(type.mutability == Mutability.VAR) { "global is immutable" }
        assign(v, origin)
    }

    /** An immutable global can be initialized once, before an instance imports it. */
    public fun init(v: Value) {
        require(type.mutability == Mutability.VAR || !initialized) { "global is immutable" }
        assign(v)
    }

    private fun assign(v: Value, origin: GcOwner? = null) {
        require(accepts(v)) { "global expects ${type.type}, received ${v.describeType()}" }
        stored = v.copyVector()
        if (v is Value.Ref) heapGuard?.writtenBy(origin)
        initialized = true
    }

    internal fun accepts(v: Value): Boolean = v.matches(type.type, typeContext)

    internal fun checkImport(import: Import, expected: GlobalType, module: Module, deferred: Boolean = false) {
        if (!deferred && stored == null) {
            throw LinkException("uninitialized global of type ${type.type}", import.module, import.field)
        }
        val compatible = type.mutability == expected.mutability && if (expected.mutability == Mutability.VAR) {
            valueTypesEquivalent(module, expected.type, typeContext, type.type)
        } else {
            valueTypeSubtypeAcross(typeContext, type.type, module, expected.type)
        }
        if (!compatible) {
            throw LinkException(
                "incompatible import: expected global type $expected, found $type",
                import.module,
                import.field,
            )
        }
    }

    internal fun markImported() {
        initialized = true
    }

    /** The checked snapshot reader already detached vector bytes before host callbacks. */
    internal fun installSnapshotValue(value: Value) {
        stored = value
        if (value is Value.Ref) heapGuard?.valid = false
        initialized = true
    }
}
