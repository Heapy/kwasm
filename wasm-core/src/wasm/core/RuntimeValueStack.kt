package io.heapy.kwasm

import io.heapy.kwasm.binary.FrozenList
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.heapTypeSubtypeAcross
import io.heapy.kwasm.ir.Scalar
import io.heapy.kwasm.ir.Scalar.F32
import io.heapy.kwasm.ir.Scalar.F64
import io.heapy.kwasm.ir.Scalar.I32
import io.heapy.kwasm.ir.Scalar.I64
import io.heapy.kwasm.ir.Scalar.V128
import io.heapy.kwasm.ir.scalarTag

/**
 * Interpreter value stack with unboxed numeric and i31 reference slots.
 *
 * Numeric [Value] wrappers remain the public boundary representation, but
 * retaining one heap object per intermediate Wasm value makes numeric loops
 * allocation-bound. This stack stores raw bits plus a compact tag and boxes
 * only when a value crosses a public or snapshot boundary.
 */
internal class RuntimeValueStack(initialCapacity: Int = 32) {
    private var tags = ByteArray(initialCapacity)
    private var bits = LongArray(initialCapacity)
    // Allocate the second word only in stacks that actually carry a vector.
    private var upper: LongArray? = null
    internal val vectorCapacity: Int get() = upper?.size ?: 0
    private var objects: Array<Value?>? = null

    // Only the local stack needs these. Keep both retained bytes and entry count
    // bounded independently of how many modules the store instantiates.
    private class LocalTemplate(val locals: List<ValType>, val tags: ByteArray?)

    private var templates: Array<LocalTemplate?>? = null
    private var templateBytes = 0

    var size: Int = 0
        private set

    val lastIndex: Int
        get() = size - 1

    val capacity: Int
        get() = tags.size

    fun isEmpty(): Boolean = size == 0

    /** Physical capacity is independent of the number of live guest slots. */
    fun reserve(required: Int) {
        require(required >= 0) { "negative stack capacity $required" }
        ensureCapacity(required)
    }

    fun appendZeroLocals(functionIndex: Int, locals: List<ValType>, module: Module) {
        if (locals.isEmpty()) return
        val end = size + locals.size
        reserve(end)
        if (locals.size >= MIN_TEMPLATE_SLOTS) {
            val template = numericLocalTags(functionIndex, locals, module)
            if (template != null) {
                template.copyInto(tags, size)
                bits.fill(0L, size, end)
                clearObjects(size, end)
                size = end
                return
            }
        }
        // Frozen declarations support indexed access. Iteration can allocate per frame.
        for (index in locals.indices) {
            when (val type = locals[index]) {
                ValType.I32 -> addLastI32(0)
                ValType.I64 -> addLastI64(0L)
                ValType.F32 -> addLastF32(0f)
                ValType.F64 -> addLastF64(0.0)
                ValType.V128 -> addLastV128(0L, 0L)
                else -> addLast(zeroOf(type, module))
            }
        }
    }

    private fun numericLocalTags(functionIndex: Int, locals: List<ValType>, module: Module): ByteArray? {
        val entries = templates ?: arrayOfNulls<LocalTemplate>(
            module.functions.size.coerceIn(1, TEMPLATE_COUNT),
        ).also { templates = it }
        val slot = functionIndex % entries.size
        val entry = entries[slot]
        if (entry != null) {
            // Different instances can use the same function index. Only reuse
            // a template for the exact list of declarations that built it.
            return if (entry.locals === locals) entry.tags else null
        }
        if (locals.size > MAX_TEMPLATE_BYTES - templateBytes) return null
        val template = ByteArray(locals.size)
        for (index in locals.indices) {
            template[index] = locals[index].scalarTag
            if (template[index] == Scalar.NONE) {
                entries[slot] = LocalTemplate(locals, null)
                templateBytes += template.size
                return null
            }
        }
        entries[slot] = LocalTemplate(locals, template)
        templateBytes += template.size
        return template
    }

    fun addLast(value: Value) {
        ensureCapacity(size + 1)
        store(size, value)
        size++
    }

    fun addLastI32(value: Int) {
        ensureCapacity(size + 1)
        tags[size] = I32
        bits[size] = value.toLong()
        objects?.set(size, null)
        size++
    }

    /** ref.i31 discards the high bit and stores the signed representation. */
    fun addLastI31(value: Int) {
        ensureCapacity(size + 1)
        tags[size] = I31
        bits[size] = (value shl 1 shr 1).toLong()
        objects?.set(size, null)
        size++
    }

    fun addLastI64(value: Long) {
        ensureCapacity(size + 1)
        tags[size] = I64
        bits[size] = value
        objects?.set(size, null)
        size++
    }

    fun addLastF32(value: Float) {
        ensureCapacity(size + 1)
        tags[size] = F32
        bits[size] = value.toRawBits().toLong()
        objects?.set(size, null)
        size++
    }

    fun addLastF64(value: Double) {
        ensureCapacity(size + 1)
        tags[size] = F64
        bits[size] = value.toRawBits()
        objects?.set(size, null)
        size++
    }

    fun addLastNumericBits(tag: Byte, value: Long) {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) check(tag in I32..F64)
        ensureCapacity(size + 1)
        tags[size] = tag
        bits[size] = if (tag == I32 || tag == F32) value.toInt().toLong() else value
        objects?.set(size, null)
        size++
    }

    fun addLastV128(low: Long, high: Long) {
        ensureCapacity(size + 1)
        setVector(size, low, high)
        size++
    }

    private fun setVector(index: Int, low: Long, high: Long) {
        tags[index] = V128
        bits[index] = low
        upperWords()[index] = high
        objects?.set(index, null)
    }

    fun isVector(index: Int): Boolean = tags[index] == V128

    fun setV128(index: Int, low: Long, high: Long) {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) checkVector(index)
        setVector(index, low, high)
    }

    fun vectorLow(index: Int): Long {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) checkVector(index)
        return bits[index]
    }

    fun vectorHigh(index: Int): Long {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) checkVector(index)
        return checkNotNull(upper)[index]
    }

    private fun checkVector(index: Int) {
        checkIndex(index)
        check(tags[index] == V128) { "value stack slot $index is not a vector" }
    }

    fun removeLast(): Value {
        val index = checkedLastIndex()
        val value = valueAt(index)
        objects?.set(index, null)
        size = index
        return value
    }

    fun removeLastI32(): Int {
        val index = size - 1
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            check(index >= 0) { "value stack is empty" }
            check(tags[index] == I32) { "value stack top is not i32" }
        }
        size = index
        return bits[index].toInt()
    }

    fun removeLastI31(): Int {
        val index = checkedLastIndex()
        if (tags[index] != I31) {
            if (removeLast().isNullRef()) throw ExecutionTrap.nullReference()
            throw ExecutionTrap.castFailure()
        }
        size = index
        return bits[index].toInt()
    }

    fun lastMatchesReference(module: Module, target: RefType): Boolean {
        val index = checkedLastIndex()
        if (tags[index] == I31) return heapTypeSubtypeAcross(null, HeapType.I31, module.typeSpace, target.heap)
        return (valueAt(index) as Value.Ref).matchesReference(target, module)
    }

    /** Both null branches consume a null and preserve a non-null reference. */
    fun branchOnNull(onNull: Boolean): Boolean {
        val isNull = lastIsNullRef()
        if (isNull) dropLast(1)
        return isNull == onNull
    }

    fun lastIsNullRef(): Boolean {
        val index = checkedLastIndex()
        return tags[index] != I31 && valueAt(index).isNullRef()
    }

    fun removeLastRefsEqual(): Boolean {
        val right = checkedLastIndex()
        val left = right - 1
        check(left >= 0) { "ref.eq needs two references" }
        if (tags[left] == I31 || tags[right] == I31) {
            val equal = tags[left] == tags[right] && bits[left] == bits[right]
            clearObjects(left, size)
            size = left
            return equal
        }
        val rhs = removeLast() as Value.Ref
        val lhs = removeLast() as Value.Ref
        return sameReference(lhs, rhs)
    }

    fun removeLastI64(): Long {
        val index = size - 1
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            check(index >= 0) { "value stack is empty" }
            check(tags[index] == I64) { "value stack top is not i64" }
        }
        size = index
        return bits[index]
    }

    fun removeLastF32(): Float {
        val index = size - 1
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            check(index >= 0) { "value stack is empty" }
            check(tags[index] == F32) { "value stack top is not f32" }
        }
        size = index
        return Float.fromBits(bits[index].toInt())
    }

    fun removeLastF64(): Double {
        val index = size - 1
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            check(index >= 0) { "value stack is empty" }
            check(tags[index] == F64) { "value stack top is not f64" }
        }
        size = index
        return Double.fromBits(bits[index])
    }

    /**
     * Pops a numeric slot as its raw bits: the two's-complement value for i32
     * and i64, and [Float.toRawBits]/[Double.toRawBits] for f32 and f64. The
     * NaN payload therefore survives unchanged.
     */
    fun removeLastNumericBits(expected: Byte = Scalar.NONE): Long {
        val index = size - 1
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            check(index >= 0) { "value stack is empty" }
            check(tags[index] in I32..F64) { "value stack top is not a numeric value" }
            check(expected == Scalar.NONE || expected == tags[index]) { "incorrect numeric operand type" }
        }
        size = index
        return bits[index]
    }

    /** Replaces the top two slots with one of them, without materializing a [Value]. */
    fun selectLast(keepFirst: Boolean) {
        val secondIndex = checkedLastIndex()
        val firstIndex = secondIndex - 1
        check(firstIndex >= 0) { "value stack holds $size values; select needs two" }
        if (!keepFirst) copySlot(secondIndex, this, firstIndex)
        objects?.set(secondIndex, null)
        size = secondIndex
    }

    fun dropLast(count: Int) {
        check(count >= 0) { "drop count $count is negative" }
        check(count <= size) { "value stack holds $size values; cannot drop $count" }
        val target = size - count
        clearObjects(target, size)
        size = target
    }

    /** Apply the deterministic profile without materializing a [Value] on every instruction. */
    fun canonicalizeTopNaN() {
        if (size == 0) return
        val index = size - 1
        when (tags[index]) {
            F32 -> if (Float.fromBits(bits[index].toInt()).isNaN()) {
                bits[index] = CANONICAL_NAN_F32.toLong()
            }
            F64 -> if (Double.fromBits(bits[index]).isNaN()) {
                bits[index] = CANONICAL_NAN_F64
            }
        }
    }

    fun visitReferences(trace: HeapTrace) {
        val slots = objects ?: return
        for (i in 0 until size) if (tags[i] == OBJECT) trace.value(slots[i])
    }

    fun last(): Value = valueAt(checkedLastIndex())

    operator fun get(index: Int): Value {
        checkIndex(index)
        return valueAt(index)
    }

    fun getI32(index: Int): Int {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            checkIndex(index)
            check(tags[index] == I32) { "value stack slot $index is not i32" }
        }
        return bits[index].toInt()
    }

    fun numericTag(index: Int): Byte {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            checkIndex(index)
            check(tags[index] in I32..F64)
        }
        return tags[index]
    }

    fun numericBits(index: Int): Long {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) numericTag(index)
        return bits[index]
    }

    /** A local's tag is fixed by its declaration. */
    fun setNumericBits(index: Int, value: Long) {
        val tag = numericTag(index)
        bits[index] = if (tag == I32 || tag == F32) value.toInt().toLong() else value
    }

    fun setI32(index: Int, value: Int) {
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) checkIndex(index)
        tags[index] = I32
        bits[index] = value.toLong()
        objects?.set(index, null)
    }

    operator fun set(index: Int, value: Value) {
        checkIndex(index)
        store(index, value)
    }

    fun copyTo(index: Int, target: RuntimeValueStack) {
        checkIndex(index)
        target.ensureCapacity(target.size + 1)
        copySlot(index, target, target.size)
        target.size++
    }

    fun copyTo(index: Int, target: RuntimeValueStack, targetIndex: Int) {
        checkIndex(index)
        target.checkIndex(targetIndex)
        copySlot(index, target, targetIndex)
    }

    fun moveLastTo(target: RuntimeValueStack, targetIndex: Int) {
        val sourceIndex = checkedLastIndex()
        target.checkIndex(targetIndex)
        copySlot(sourceIndex, target, targetIndex)
        objects?.set(sourceIndex, null)
        size = sourceIndex
    }

    fun moveTopTo(target: RuntimeValueStack, count: Int) {
        require(count >= 0) { "count must be non-negative" }
        check(size >= count) {
            "value stack underflow: need $count values, have $size"
        }
        if (count == 0 || target === this) return
        val sourceStart = size - count
        target.reserve(target.size + count)
        repeat(count) { offset ->
            copySlot(sourceStart + offset, target, target.size + offset)
        }
        target.size += count
        clearObjects(sourceStart, size)
        size = sourceStart
    }

    fun retainTopAt(base: Int, count: Int) {
        require(count >= 0) { "count must be non-negative" }
        check(base in 0..size) {
            "value stack base $base is outside 0..$size"
        }
        check(size - base >= count) {
            "value stack underflow: need $count values above base $base, have ${size - base}"
        }
        val oldSize = size
        val sourceStart = oldSize - count
        if (sourceStart == base) return
        repeat(count) { offset ->
            copySlot(sourceStart + offset, this, base + offset)
        }
        val newSize = base + count
        clearObjects(newSize, oldSize)
        size = newSize
    }

    fun truncate(newSize: Int) {
        check(newSize in 0..size) {
            "value stack height $newSize is outside 0..$size"
        }
        clearObjects(newSize, size)
        size = newSize
    }

    fun clear() {
        clearObjects(0, size)
        size = 0
    }

    fun toList(): List<Value> = List(size, ::valueAt)

    fun toList(fromIndex: Int, count: Int): List<Value> {
        require(count >= 0) { "count must be non-negative" }
        check(fromIndex >= 0 && fromIndex <= size - count) {
            "value stack range at $fromIndex with count $count is outside 0 until $size"
        }
        return List(count) { offset -> valueAt(fromIndex + offset) }
    }

    private fun store(index: Int, value: Value) {
        when (value) {
            is Value.I32 -> {
                tags[index] = I32
                bits[index] = value.v.toLong()
                objects?.set(index, null)
            }
            is Value.I64 -> {
                tags[index] = I64
                bits[index] = value.v
                objects?.set(index, null)
            }
            is Value.F32 -> {
                tags[index] = F32
                bits[index] = value.v.toRawBits().toLong()
                objects?.set(index, null)
            }
            is Value.F64 -> {
                tags[index] = F64
                bits[index] = value.v.toRawBits()
                objects?.set(index, null)
            }
            is Value.V128 -> setVector(index, value.word(0), value.word(8))
            is Value.Ref.I31 -> {
                tags[index] = I31
                bits[index] = value.value.toLong()
                objects?.set(index, null)
            }
            else -> {
                tags[index] = OBJECT
                bits[index] = 0
                objectSlots()[index] = value
            }
        }
    }

    private fun valueAt(index: Int): Value = when (tags[index]) {
        I32 -> Value.I32(bits[index].toInt())
        I64 -> Value.I64(bits[index])
        F32 -> Value.F32(Float.fromBits(bits[index].toInt()))
        F64 -> Value.F64(Double.fromBits(bits[index]))
        V128 -> vector(bits[index], vectorHigh(index))
        I31 -> Value.Ref.I31(bits[index].toInt())
        OBJECT -> checkNotNull(objects?.get(index)) { "object value stack slot is empty" }
        else -> error("unknown value stack tag ${tags[index]}")
    }

    private fun copySlot(
        sourceIndex: Int,
        target: RuntimeValueStack,
        targetIndex: Int,
    ) {
        val tag = tags[sourceIndex]
        target.tags[targetIndex] = tag
        target.bits[targetIndex] = bits[sourceIndex]
        if (tag == V128) target.upperWords()[targetIndex] = checkNotNull(upper)[sourceIndex]
        val value = objects?.get(sourceIndex)
        if (value == null) {
            target.objects?.set(targetIndex, null)
        } else {
            target.objectSlots()[targetIndex] = value
        }
    }

    private fun upperWords(): LongArray =
        upper ?: LongArray(capacity).also { upper = it }

    private fun objectSlots(): Array<Value?> =
        objects ?: arrayOfNulls<Value>(capacity).also { objects = it }

    private fun clearObjects(fromIndex: Int, toIndex: Int) {
        objects?.fill(null, fromIndex, toIndex)
    }

    private fun checkedLastIndex(): Int {
        check(size > 0) { "value stack is empty" }
        return size - 1
    }

    private fun checkIndex(index: Int) {
        check(index in 0 until size) {
            "value stack index $index is outside 0 until $size"
        }
    }

    private fun ensureCapacity(required: Int) {
        if (required > tags.size) growTo(required)
    }

    private fun growTo(required: Int) {
        val capacity = maxOf(required, tags.size.coerceIn(1, Int.MAX_VALUE / 2) * 2)
        tags = tags.copyOf(capacity)
        bits = bits.copyOf(capacity)
        upper = upper?.copyOf(capacity)
        objects = objects?.copyOf(capacity)
    }

    private companion object {
        const val MIN_TEMPLATE_SLOTS = 8
        const val TEMPLATE_COUNT = 128
        const val MAX_TEMPLATE_BYTES = 64 * 1024
        const val OBJECT: Byte = 5
        const val I31: Byte = 6
    }
}

internal fun RuntimeValueStack.takeTop(count: Int): List<Value> {
    if (count < 0 || size < count) {
        throw ExecutionTrap(
            TrapKind.UNREACHABLE_PARENT,
            "value stack underflow: need $count values, have $size",
        )
    }
    if (count == 0) return emptyList()
    // Materialize the suffix in order. Repeated front insertion shifts
    // all earlier arguments on every pop for wide host calls and throws.
    val base = size - count
    val values = FrozenList(count) { get(base + it) }
    truncate(base)
    return values
}
