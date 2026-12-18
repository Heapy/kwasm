package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.SlotKind
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.slotKind

/** Number of raw bytes per numeric array element, or zero for tagged references. */
@InternalKwasmApi
public val StorageType.numericWidth: Int
    get() = when (val kind = slotKind()) {
        SlotKind.REF -> 0
        else -> kind.width
    }

/** One identity and one storage layout per guest object. Stack transfers keep scalars unboxed. */
@ExperimentalKwasmApi
public sealed class GcObject(owner: Instance?, public val typeIndex: Int) : GuestHeapNode() {
    internal var owner: GcOwner? = owner?.gcOwner

    @InternalKwasmApi
    public fun belongsTo(instance: Instance): Boolean = owner === instance.gcOwner

    internal abstract fun kind(index: Int): SlotKind
    internal abstract fun bits(index: Int): Long
    internal abstract fun putBits(index: Int, bits: Long)
    internal abstract fun vector(index: Int): Value.V128
    internal abstract fun putVector(index: Int, value: Value.V128)
    internal abstract fun reference(index: Int): Value.Ref
    internal abstract fun putReference(index: Int, value: Value.Ref, origin: GcOwner? = null)

    final override fun get(index: Int): Value = when (kind(index)) {
        SlotKind.I8, SlotKind.I16, SlotKind.I32 -> Value.I32(bits(index).toInt())
        SlotKind.I64 -> Value.I64(bits(index))
        SlotKind.F32 -> Value.F32(Float.fromBits(bits(index).toInt()))
        SlotKind.F64 -> Value.F64(Double.fromBits(bits(index)))
        SlotKind.V128 -> vector(index)
        SlotKind.REF -> reference(index)
    }

    @InternalKwasmApi
    public operator fun set(index: Int, value: Value) {
        when (kind(index)) {
            SlotKind.I8, SlotKind.I16, SlotKind.I32 -> putBits(index, value.asI32().toLong())
            SlotKind.I64 -> putBits(index, value.asI64())
            SlotKind.F32 -> putBits(index, value.asF32().toRawBits().toLong())
            SlotKind.F64 -> putBits(index, value.asF64().toRawBits())
            SlotKind.V128 -> putVector(index, value as Value.V128)
            SlotKind.REF -> putReference(index, value as Value.Ref)
        }
    }

    /** Check the serialized tag before writing to typed storage, including unreachable nodes. */
    @InternalKwasmApi
    public fun restoreSlot(index: Int, value: Value) {
        val valid = when (kind(index)) {
            SlotKind.I8 -> value is Value.I32 && value.v in 0..255
            SlotKind.I16 -> value is Value.I32 && value.v in 0..65535
            SlotKind.I32 -> value is Value.I32
            SlotKind.I64 -> value is Value.I64
            SlotKind.F32 -> value is Value.F32
            SlotKind.F64 -> value is Value.F64
            SlotKind.V128 -> value is Value.V128 && value.bytes.size == 16
            SlotKind.REF -> value is Value.Ref
        }
        if (!valid) throw SnapshotFormatException("invalid value for ${kind(index)} slot $index")
        this[index] = value
    }

    internal fun popFrom(index: Int, stack: RuntimeValueStack, origin: GcOwner? = null) {
        when (kind(index)) {
            SlotKind.REF -> putReference(index, stack.removeLast() as Value.Ref, origin)
            SlotKind.V128 -> putVector(index, stack.removeLast() as Value.V128)
            else -> putBits(index, stack.removeLastNumericBits())
        }
    }

    internal fun pushTo(index: Int, stack: RuntimeValueStack, signed: Boolean) {
        when (kind(index)) {
            SlotKind.I8 -> {
                val value = bits(index).toInt()
                stack.addLastI32(if (signed) value.toByte().toInt() else value)
            }
            SlotKind.I16 -> {
                val value = bits(index).toInt()
                stack.addLastI32(if (signed) value.toShort().toInt() else value)
            }
            SlotKind.I32 -> stack.addLastI32(bits(index).toInt())
            SlotKind.I64 -> stack.addLastI64(bits(index))
            SlotKind.F32 -> stack.addLastF32(Float.fromBits(bits(index).toInt()))
            SlotKind.F64 -> stack.addLastF64(Double.fromBits(bits(index)))
            SlotKind.V128 -> stack.addLast(vector(index))
            SlotKind.REF -> stack.addLast(reference(index))
        }
    }
}

/** A guest array owns exactly one primitive array or one array of references. */
@ExperimentalKwasmApi
public class ArrayObject @InternalKwasmApi constructor(
    owner: Instance?,
    typeIndex: Int,
    @InternalKwasmApi public val storage: StorageType,
    override val size: Int,
) : GcObject(owner, typeIndex) {
    internal val kind = storage.slotKind()
    private val data: Any = when (kind) {
        SlotKind.I8 -> ByteArray(size)
        SlotKind.I16 -> ShortArray(size)
        SlotKind.I32, SlotKind.F32 -> IntArray(size)
        SlotKind.I64, SlotKind.F64 -> LongArray(size)
        SlotKind.V128 -> {
            require(size <= Int.MAX_VALUE / 16)
            ByteArray(size * 16)
        }
        SlotKind.REF -> arrayOfNulls<Value.Ref>(size)
    }

    @Suppress("UNCHECKED_CAST")
    private val references get() = data as Array<Value.Ref?>

    @InternalKwasmApi
    public val isNumeric: Boolean get() = kind != SlotKind.REF

    internal override fun kind(index: Int): SlotKind = kind
    internal override fun reference(index: Int): Value.Ref = checkNotNull(references[index])
    internal override fun putReference(index: Int, value: Value.Ref, origin: GcOwner?) {
        references[index] = value
        owner?.guard?.writtenBy(origin)
    }
    internal override fun vector(index: Int): Value.V128 {
        check(index in indices)
        return Value.V128((data as ByteArray).copyOfRange(index * 16, index * 16 + 16))
    }
    internal override fun putVector(index: Int, value: Value.V128) {
        require(value.bytes.size == 16 && index in indices)
        value.bytes.copyInto(data as ByteArray, index * 16)
    }

    internal override fun bits(index: Int): Long = when (kind) {
        SlotKind.I8 -> (data as ByteArray)[index].toLong() and 0xff
        SlotKind.I16 -> (data as ShortArray)[index].toLong() and 0xffff
        SlotKind.I32, SlotKind.F32 -> (data as IntArray)[index].toLong()
        SlotKind.I64, SlotKind.F64 -> (data as LongArray)[index]
        else -> error("not a scalar")
    }

    internal override fun putBits(index: Int, bits: Long) {
        when (kind) {
            SlotKind.I8 -> (data as ByteArray)[index] = bits.toByte()
            SlotKind.I16 -> (data as ShortArray)[index] = bits.toShort()
            SlotKind.I32, SlotKind.F32 -> (data as IntArray)[index] = bits.toInt()
            SlotKind.I64, SlotKind.F64 -> (data as LongArray)[index] = bits
            else -> error("not a scalar")
        }
    }

    internal fun fill(value: Value, start: Int = 0, end: Int = size, origin: GcOwner? = null) {
        when (kind) {
            SlotKind.I8 -> (data as ByteArray).fill(value.asI32().toByte(), start, end)
            SlotKind.I16 -> (data as ShortArray).fill(value.asI32().toShort(), start, end)
            SlotKind.I32 -> (data as IntArray).fill(value.asI32(), start, end)
            SlotKind.I64 -> (data as LongArray).fill(value.asI64(), start, end)
            SlotKind.F32 -> (data as IntArray).fill(value.asF32().toRawBits(), start, end)
            SlotKind.F64 -> (data as LongArray).fill(value.asF64().toRawBits(), start, end)
            SlotKind.V128 -> for (i in start until end) putVector(i, value as Value.V128)
            SlotKind.REF -> {
                references.fill(value as Value.Ref, start, end)
                owner?.guard?.writtenBy(origin)
            }
        }
    }

    internal fun copyInto(target: ArrayObject, offset: Int, start: Int, count: Int, origin: GcOwner? = null) {
        check(kind == target.kind)
        val end = start + count
        when (kind) {
            SlotKind.I8 -> (data as ByteArray).copyInto(target.data as ByteArray, offset, start, end)
            SlotKind.I16 -> (data as ShortArray).copyInto(target.data as ShortArray, offset, start, end)
            SlotKind.I32, SlotKind.F32 -> (data as IntArray).copyInto(target.data as IntArray, offset, start, end)
            SlotKind.I64, SlotKind.F64 -> (data as LongArray).copyInto(target.data as LongArray, offset, start, end)
            SlotKind.V128 -> (data as ByteArray).copyInto(target.data as ByteArray, offset * 16, start * 16, end * 16)
            SlotKind.REF -> {
                references.copyInto(target.references, offset, start, end)
                target.owner?.guard?.writtenBy(origin)
            }
        }
    }

    /** Read raw guest data or normalize floating-point NaNs when restoring a portable snapshot. */
    @InternalKwasmApi
    public fun readBytes(bytes: ByteArray, offset: Int, start: Int, count: Int, canonicalize: Boolean) {
        val width = kind.width
        require(isNumeric && start >= 0 && count >= 0 && start <= size - count)
        require(offset >= 0 && count.toLong() * width <= bytes.size - offset)
        when (kind) {
            SlotKind.I8, SlotKind.V128 -> bytes.copyInto(data as ByteArray, start * width, offset, offset + count * width)
            SlotKind.I16 -> {
                val shorts = data as ShortArray
                repeat(count) { i ->
                    val p = offset + i * 2
                    shorts[start + i] = ((bytes[p].toInt() and 255) or (bytes[p + 1].toInt() shl 8)).toShort()
                }
            }
            SlotKind.I32, SlotKind.F32 -> {
                val ints = data as IntArray
                val floats = canonicalize && kind == SlotKind.F32
                repeat(count) { i ->
                    val bits = bytes.readWord(offset + i * 4)
                    ints[start + i] = if (floats && Float.fromBits(bits).isNaN()) CANONICAL_NAN_F32 else bits
                }
            }
            SlotKind.I64, SlotKind.F64 -> {
                val longs = data as LongArray
                val doubles = canonicalize && kind == SlotKind.F64
                repeat(count) { i ->
                    val bits = bytes.readDoubleWord(offset + i * 8)
                    longs[start + i] = if (doubles && Double.fromBits(bits).isNaN()) CANONICAL_NAN_F64 else bits
                }
            }
            SlotKind.REF -> error("reference arrays have no byte representation")
        }
    }

    /** Write directly into the final snapshot buffer, always little-endian. */
    @InternalKwasmApi
    public fun writeSnapshotBytes(bytes: ByteArray, offset: Int) {
        require(isNumeric && offset >= 0 && size.toLong() * kind.width <= bytes.size - offset)
        when (kind) {
            SlotKind.I8, SlotKind.V128 -> (data as ByteArray).copyInto(bytes, offset)
            SlotKind.I16 -> (data as ShortArray).forEachIndexed { i, value ->
                bytes[offset + i * 2] = value.toByte()
                bytes[offset + i * 2 + 1] = (value.toInt() shr 8).toByte()
            }
            SlotKind.I32, SlotKind.F32 -> {
                val floats = kind == SlotKind.F32
                (data as IntArray).forEachIndexed { i, bits ->
                    bytes.writeWord(offset + i * 4, if (floats && Float.fromBits(bits).isNaN()) CANONICAL_NAN_F32 else bits)
                }
            }
            SlotKind.I64, SlotKind.F64 -> {
                val doubles = kind == SlotKind.F64
                (data as LongArray).forEachIndexed { i, bits ->
                    bytes.writeDoubleWord(offset + i * 8, if (doubles && Double.fromBits(bits).isNaN()) CANONICAL_NAN_F64 else bits)
                }
            }
            SlotKind.REF -> error("reference arrays have no byte representation")
        }
    }
}

@ExperimentalKwasmApi
public class StructObject @InternalKwasmApi constructor(
    owner: Instance?,
    typeIndex: Int,
    type: StructType,
) : GcObject(owner, typeIndex) {
    internal val layout = type.layout
    private val words = if (layout.words == 0) null else LongArray(layout.words)
    private val refs = if (layout.referenceIndices.isEmpty()) null else arrayOfNulls<Value.Ref>(layout.referenceIndices.size)
    override val size: Int get() = layout.kinds.size

    @InternalKwasmApi
    public fun hasLayoutOf(type: StructType): Boolean = layout === type.layout

    /** Visit edges in declaration order without boxing the intervening scalar fields. */
    @InternalKwasmApi
    public fun visitReferences(visit: (Int, Value.Ref) -> Unit) {
        for (index in layout.referenceIndices) visit(index, reference(index))
    }

    internal override fun kind(index: Int): SlotKind = layout.kinds[index]
    internal override fun reference(index: Int): Value.Ref = checkNotNull(refs!![layout.offsets[index]])
    internal override fun putReference(index: Int, value: Value.Ref, origin: GcOwner?) {
        refs!![layout.offsets[index]] = value
        owner?.guard?.writtenBy(origin)
    }
    internal override fun bits(index: Int): Long = words!![layout.offsets[index]]
    internal override fun putBits(index: Int, bits: Long) {
        words!![layout.offsets[index]] = when (kind(index)) {
            SlotKind.I8 -> bits and 0xff
            SlotKind.I16 -> bits and 0xffff
            else -> bits
        }
    }

    internal override fun vector(index: Int): Value.V128 {
        val offset = layout.offsets[index]
        val bytes = ByteArray(16)
        bytes.writeDoubleWord(0, words!![offset])
        bytes.writeDoubleWord(8, words[offset + 1])
        return Value.V128(bytes)
    }

    internal override fun putVector(index: Int, value: Value.V128) {
        require(value.bytes.size == 16)
        val offset = layout.offsets[index]
        words!![offset] = value.bytes.readDoubleWord(0)
        words[offset + 1] = value.bytes.readDoubleWord(8)
    }
}

internal fun Instance.newStruct(typeIndex: Int, defaults: Boolean, constants: RuntimeValueStack? = null): StructObject {
    val type = module.types[typeIndex] as StructType
    store.gcHeap.reserve(GcHeapCost.struct(type), this, constants)
    val struct = StructObject(this, typeIndex, type)
    if (defaults) {
        for (index in type.layout.referenceIndices) {
            val storage = type.fields[index].storage as StorageType.Value
            struct.putReference(index, zeroOf(storage.type, module) as Value.Ref, gcOwner)
        }
    }
    store.config.listener?.onStructAllocated(type)
    return struct
}

internal fun Instance.newArray(
    typeIndex: Int,
    size: Int,
    defaults: Boolean = false,
    constants: RuntimeValueStack? = null,
): ArrayObject {
    val type = module.types[typeIndex] as ArrayType
    val storage = type.field.storage
    store.config.limits.checkedArrayLength(size)
    if (size > Int.MAX_VALUE / 16 && storage.slotKind() == SlotKind.V128) {
        throw ExecutionTrap(TrapKind.ARRAY_TOO_LARGE)
    }
    store.gcHeap.reserve(GcHeapCost.array(storage, size), this, constants)
    val array = ArrayObject(this, typeIndex, storage, size)
    if (defaults && !array.isNumeric) {
        array.fill(zeroOf((storage as StorageType.Value).type, module), origin = gcOwner)
    }
    store.config.listener?.onArrayAllocated(type, size)
    return array
}
