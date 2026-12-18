package io.heapy.kwasm

import io.heapy.kwasm.binary.FrozenList
import io.heapy.kwasm.binary.TypeSpace
import io.heapy.kwasm.binary.frozen

/**
 * A value crossing the embedding API. The interpreter keeps numeric operands in primitive slots.
 * Function references can retain an instance. An external reference can be a token, a host
 * object or a guest reference externalized by the guest.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class Value {
    public data class I32(public val v: Int) : Value() {
        override fun toString(): String = "i32:${v}"
    }
    public data class I64(public val v: Long) : Value() {
        override fun toString(): String = "i64:${v}"
    }
    public data class F32(public val v: Float) : Value() {
        override fun toString(): String = "f32:${v}"
    }
    public data class F64(public val v: Double) : Value() {
        override fun toString(): String = "f64:${v}"
    }
    public data class V128(public val bytes: ByteArray) : Value() {
        override fun equals(other: Any?): Boolean =
            other is V128 && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "v128"
    }
    public sealed class Ref : Value() {
        public data class Func(
            public val index: Int,
            /** Defining instance. Null denotes the null sentinel or a detached local reference. */
            public val owner: Instance? = null,
        ) : Ref() {
            override fun toString(): String = if (index < 0) "ref.null" else "ref.func#$index"
        }
        public data class Extern(public val handle: Int) : Ref() {
            override fun toString(): String = "ref.extern#$handle"
        }
        /** Arbitrary host value carried by an externref. Null denotes ref.null extern. */
        public class Host(public val value: Any?) : Ref() {
            override fun equals(other: Any?): Boolean =
                other is Host && (value === other.value || value == other.value)
            override fun hashCode(): Int = value?.hashCode() ?: 0
            override fun toString(): String = if (value == null) "ref.null extern" else "externref"
        }
        /** Signed 31-bit reference. Use the sign-extended value of the low 31 bits. */
        public data class I31(public val value: Int) : Ref() {
            init {
                require(value in -0x4000_0000..0x3fff_ffff) { "i31 reference is out of range: $value" }
            }
        }
        /** A nullable reference to a guest struct or array object. */
        public data class Gc(public val value: GcObject?) : Ref()
        /** A nullable standardized exception reference. */
        public data class Exn(public val value: GuestException?) : Ref()
        /**
         * A non-null opaque host reference internalized by any.convert_extern.
         * Null converts to [NULL_GC] and a boxed guest converts to the original guest reference.
         */
        public data class AnyExtern(public val external: Ref) : Ref() {
            init {
                val opaque = when (external) {
                    is Extern -> external.handle >= 0
                    is Host -> external.value != null && external.value !is ExternalizedGuest
                    else -> false
                }
                require(opaque) { "a converted externref must wrap a non-null opaque host reference" }
            }
        }
    }

    public companion object {
        public val NULL_FUNC: Ref.Func = Ref.Func(-1)
        public val NULL_EXTERN: Ref.Extern = Ref.Extern(-1)
        public val NULL_GC: Ref.Gc = Ref.Gc(null)
        public val NULL_EXN: Ref.Exn = Ref.Exn(null)
    }
}

/** Numeric vectors have value semantics even though their public byte array is mutable. */
internal fun Value.copyVector(): Value = if (this is Value.V128) Value.V128(bytes.copyOf()) else this

internal const val CANONICAL_NAN_F32: Int = 0x7fc0_0000
internal const val CANONICAL_NAN_F64: Long = 0x7ff8_0000_0000_0000L

internal fun Value.canonicalizeNaN(enabled: Boolean): Value {
    if (!enabled) return this
    return when (this) {
        is Value.F32 -> if (v.isNaN()) Value.F32(Float.fromBits(CANONICAL_NAN_F32)) else this
        is Value.F64 -> if (v.isNaN()) Value.F64(Double.fromBits(CANONICAL_NAN_F64)) else this
        else -> this
    }
}

/** Unique per instance. Both fields are detached from the instance and its execution state. */
internal class GcOwner(val typeSpace: TypeSpace, val guard: HeapGuard?)

/** Heap edges have identity semantics, including empty objects and cycles. */
@ExperimentalKwasmApi
public sealed class GuestHeapNode {
    public abstract val size: Int
    public val indices: IntRange get() = 0 until size
    public abstract operator fun get(index: Int): Value

    /** Materialize the immediate slots, boxing primitive fields and elements. */
    public fun toList(): List<Value> = List(size, ::get)
}

/** Only runtime-created boxes can expose a guest node through an externref. */
internal fun Value?.heapNode(): GuestHeapNode? = when (this) {
    is Value.Ref.Gc -> value
    is Value.Ref.Exn -> value
    is Value.Ref.Host -> (externalizedGuestOrNull() as? Value.Ref.Gc)?.value
    else -> null
}

/** The exception owns its argument list. A snapshot shell is filled once, after all ids exist. */
@ExperimentalKwasmApi
public class GuestException : GuestHeapNode {
    public lateinit var tag: TagInstance
        internal set
    public val tagIndex: Int?
    override val size: Int
    private var payload: List<Value>? = null
    public val arguments: List<Value> get() = checkNotNull(payload)
    override fun get(index: Int): Value = arguments[index]

    public constructor(tag: TagInstance, arguments: List<Value>, tagIndex: Int? = null) {
        this.tag = tag
        this.tagIndex = tagIndex
        payload = arguments.frozen()
        size = arguments.size
    }

    @InternalKwasmApi
    public constructor(tagIndex: Int, arity: Int) {
        this.tagIndex = tagIndex
        size = arity
    }

    @InternalKwasmApi
    public fun restoreArguments(read: (Int) -> Value) {
        check(payload == null)
        payload = FrozenList(size, read)
    }

    internal fun bindSnapshotFunctions(owner: Instance) {
        if (arguments.any { it is Value.Ref.Func && it.index >= 0 && it.owner == null }) {
            payload = FrozenList(size) { arguments[it].bindSnapshotFunction(owner) }
        }
    }
}

@io.heapy.kwasm.ExperimentalKwasmApi
public fun Value.asI32(): Int = (this as Value.I32).v
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Value.asI64(): Long = (this as Value.I64).v
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Value.asF32(): Float = (this as Value.F32).v
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Value.asF64(): Double = (this as Value.F64).v
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Value.asFuncRef(): Value.Ref.Func = this as Value.Ref.Func
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Value.isNullRef(): Boolean =
    when (this) {
        is Value.Ref.Func -> index < 0
        is Value.Ref.Extern -> handle < 0
        is Value.Ref.Host -> value == null
        is Value.Ref.Gc -> value == null
        is Value.Ref.Exn -> value == null
        is Value.Ref.I31 -> false
        is Value.Ref.AnyExtern -> false
        else -> false
    }

/** Only the runtime can box a guest reference. Arbitrary host payloads stay opaque. */
@io.heapy.kwasm.ExperimentalKwasmApi
private data class ExternalizedGuest(val reference: Value.Ref)

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public fun Value.Ref.Host.externalizedGuestOrNull(): Value.Ref? =
    (value as? ExternalizedGuest)?.reference

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public fun Value.Ref.externalizeAny(): Value.Ref = when {
    isNullRef() -> Value.NULL_EXTERN
    this is Value.Ref.AnyExtern -> external
    this is Value.Ref.I31 || this is Value.Ref.Gc -> Value.Ref.Host(ExternalizedGuest(this))
    else -> throw ExecutionTrap.castFailure()
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
internal fun Value.Ref.internalizeExtern(): Value.Ref = when {
    isNullRef() -> Value.NULL_GC
    this is Value.Ref.Host -> externalizedGuestOrNull() ?: Value.Ref.AnyExtern(this)
    this is Value.Ref.Extern -> Value.Ref.AnyExtern(this)
    else -> throw ExecutionTrap.castFailure()
}

/** Snapshots canonicalize NaNs, preserve signed zero and compare host references by identity. */
internal fun Value.sameSnapshotValue(other: Value): Boolean = when (this) {
    is Value.F32 -> other is Value.F32 && v.toBits() == other.v.toBits()
    is Value.F64 -> other is Value.F64 && v.toBits() == other.v.toBits()
    is Value.Ref -> other is Value.Ref && sameReference(
        (this as? Value.Ref.Host)?.externalizedGuestOrNull() ?: this,
        (other as? Value.Ref.Host)?.externalizedGuestOrNull() ?: other,
    )
    else -> this == other
}

internal tailrec fun sameReference(left: Value.Ref, right: Value.Ref): Boolean = when {
    left.isNullRef() && right.isNullRef() -> true
    left is Value.Ref.I31 && right is Value.Ref.I31 -> left.value == right.value
    left is Value.Ref.Func && right is Value.Ref.Func ->
        left.index == right.index && left.owner === right.owner
    left is Value.Ref.Extern && right is Value.Ref.Extern -> left.handle == right.handle
    left is Value.Ref.Host && right is Value.Ref.Host -> left.value === right.value
    left is Value.Ref.Gc && right is Value.Ref.Gc -> left.value === right.value
    left is Value.Ref.Exn && right is Value.Ref.Exn -> left.value === right.value
    left is Value.Ref.AnyExtern && right is Value.Ref.AnyExtern ->
        sameReference(left.external, right.external)
    else -> false
}
