package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.SlotKind
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.slotKind
import io.heapy.kwasm.ir.laneMask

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

    internal fun integerBits(index: Int, kind: SlotKind, signed: Boolean): Long {
        val value = bits(index)
        return when {
            signed && kind == SlotKind.I8 -> value.toByte().toLong()
            signed && kind == SlotKind.I16 -> value.toShort().toLong()
            kind == SlotKind.I32 -> value.toInt().toLong()
            else -> value
        }
    }

    internal fun pushTo(index: Int, stack: RuntimeValueStack, signed: Boolean) {
        when (val kind = kind(index)) {
            SlotKind.I8, SlotKind.I16, SlotKind.I32 -> stack.addLastI32(integerBits(index, kind, signed).toInt())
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
    internal fun containsIndex(index: Int): Boolean = index.toUInt() < size.toUInt()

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

    // The caller checks the full byte range, including both halves of a
    // vector, before touching any element. Keep arithmetic wide up to indexing.
    internal fun loadBits(address: Long, bytes: Int): Long {
        if (data is ByteArray) {
            val p = address.toInt()
            return when (bytes) {
                1 -> data[p].toLong() and 255L
                2 -> data.readHalfWord(p).toLong()
                4 -> data.readWord(p).toLong() and 0xffff_ffffL
                8 -> data.readDoubleWord(p)
                else -> error("invalid access size")
            }
        }
        val width = kind.width
        var index = (address / width).toInt()
        var start = address.toInt() and (width - 1)
        if (start == 0 && width == bytes) return bits(index) and laneMask(bytes * 8)
        var read = 0
        var result = 0L
        while (read < bytes) {
            val length = minOf(width - start, bytes - read)
            val chunk = (bits(index++) ushr (start * 8)) and laneMask(length * 8)
            result = result or (chunk shl (read * 8))
            read += length
            start = 0
        }
        return result
    }

    internal fun storeBits(address: Long, bytes: Int, value: Long) {
        if (data is ByteArray) {
            val p = address.toInt()
            when (bytes) {
                1 -> data[p] = value.toByte()
                2 -> data.writeHalfWord(p, value.toInt())
                4 -> data.writeWord(p, value.toInt())
                8 -> data.writeDoubleWord(p, value)
                else -> error("invalid access size")
            }
            return
        }
        val width = kind.width
        var index = (address / width).toInt()
        var start = address.toInt() and (width - 1)
        var written = 0
        while (written < bytes) {
            val length = minOf(width - start, bytes - written)
            val chunk = value ushr (written * 8)
            if (length == width) {
                putBits(index, chunk)
            } else {
                val shift = start * 8
                val mask = laneMask(length * 8) shl shift
                putBits(index, (bits(index) and mask.inv()) or ((chunk shl shift) and mask))
            }
            written += length
            index++
            start = 0
        }
    }

    /** Guest data and snapshots both contain raw bits. */
    @InternalKwasmApi
    public fun readBytes(bytes: ByteArray, offset: Int, start: Int, count: Int) {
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
                repeat(count) { i ->
                    ints[start + i] = bytes.readWord(offset + i * 4)
                }
            }
            SlotKind.I64, SlotKind.F64 -> {
                val longs = data as LongArray
                repeat(count) { i ->
                    longs[start + i] = bytes.readDoubleWord(offset + i * 8)
                }
            }
            SlotKind.REF -> error("reference arrays have no byte representation")
        }
    }

    /** Copy an element-aligned range in little-endian order. */
    @InternalKwasmApi
    public fun writeSnapshotBytes(
        bytes: ByteArray,
        offset: Int,
        from: Int = 0,
        length: Int = size * kind.width - from,
    ) {
        val width = kind.width
        require(isNumeric && from >= 0 && length >= 0 && from.toLong() + length <= size.toLong() * width)
        require(from % width == 0 && length % width == 0 && offset in 0..bytes.size - length)
        val start = from / width
        val count = length / width
        when (kind) {
            SlotKind.I8, SlotKind.V128 -> (data as ByteArray).copyInto(bytes, offset, from, from + length)
            SlotKind.I16 -> {
                val shorts = data as ShortArray
                repeat(count) { i -> bytes.writeHalfWord(offset + i * 2, shorts[start + i].toInt()) }
            }
            SlotKind.I32, SlotKind.F32 -> {
                val ints = data as IntArray
                repeat(count) { i -> bytes.writeWord(offset + i * 4, ints[start + i]) }
            }
            SlotKind.I64, SlotKind.F64 -> {
                val longs = data as LongArray
                repeat(count) { i -> bytes.writeDoubleWord(offset + i * 8, longs[start + i]) }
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
    private val refs = if (layout.referenceCount == 0) null else arrayOfNulls<Value.Ref>(layout.referenceCount)

    /** The optional descriptor occupies the last physical reference slot, outside the field namespace. */
    @InternalKwasmApi
    public val descriptor: Value.Ref.Gc? get() =
        if (layout.hasDescriptor) refs!!.last() as Value.Ref.Gc? else null

    @InternalKwasmApi
    public val hasDescriptor: Boolean get() = layout.hasDescriptor

    @InternalKwasmApi
    public fun initializeDescriptor(reference: Value.Ref.Gc) {
        val storage = checkNotNull(refs)
        check(layout.hasDescriptor && storage.last() == null && reference.value is StructObject)
        storage[storage.lastIndex] = reference
    }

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

internal fun Instance.newStruct(typeIndex: Int, defaults: Boolean): StructObject {
    val type = module.types[typeIndex] as StructType
    store.gcHeap.reserve(GcHeapCost.struct(type))
    val struct = StructObject(this, typeIndex, type)
    if (defaults) {
        for (index in type.layout.referenceIndices) {
            val storage = type.fields[index].storage as StorageType.Value
            struct.putReference(index, zeroOf(storage.type, module) as Value.Ref, gcOwner)
        }
    }
    return struct
}

internal fun Instance.newArray(
    typeIndex: Int,
    size: Int,
    defaults: Boolean = false,
): ArrayObject {
    val type = module.types[typeIndex] as ArrayType
    val storage = type.field.storage
    store.config.limits.checkedArrayLength(size)
    if (size > Int.MAX_VALUE / 16 && storage.slotKind() == SlotKind.V128) {
        throw ExecutionTrap(TrapKind.ARRAY_TOO_LARGE)
    }
    store.gcHeap.reserve(GcHeapCost.array(storage, size))
    val array = ArrayObject(this, typeIndex, storage, size)
    if (defaults && !array.isNumeric) {
        array.fill(zeroOf((storage as StorageType.Value).type, module), origin = gcOwner)
    }
    return array
}
