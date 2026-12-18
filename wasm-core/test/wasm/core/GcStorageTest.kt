package io.heapy.kwasm

import io.heapy.kwasm.binary.AnyRefType
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class GcStorageTest {
    private val kinds = listOf(
        StorageType.I8, StorageType.I16, StorageType.Value(ValType.I32), StorageType.Value(ValType.I64),
        StorageType.Value(ValType.F32), StorageType.Value(ValType.F64), StorageType.Value(ValType.V128),
    )

    @Test
    fun allNumericWidthsHaveExactByteOrderAndSupportOverlap() {
        for (storage in kinds) {
            val width = storage.numericWidth
            val elements = GcArrayElements(storage, 5)
            val bytes = ByteArray(width * 5 + 2) { (it * 17 + 129).toByte() }
            elements.readBytes(bytes, 1, 0, 5, canonicalize = false)
            val expected = elements.toList()
            elements.copyInto(elements, 1, 0, 4)
            assertEquals(listOf(expected[0]) + expected.take(4), elements)
            elements.copyInto(elements, 0, 1, 4)
            assertEquals(expected.take(4) + expected[3], elements)
            elements.readBytes(bytes, 1 + width * 4, 4, 1, canonicalize = false)
            val output = ByteArray(bytes.size) { 0x7f }
            elements.writeSnapshotBytes(output, 1)
            assertContentEquals(bytes.copyOf().apply { this[0] = 0x7f; this[lastIndex] = 0x7f }, output)
            assertFailsWith<IllegalArgumentException> { elements.readBytes(bytes, 3, 0, 5, canonicalize = false) }
            assertEquals(expected, elements)
            elements.fill(expected[0], 1, 4)
            assertEquals(List(4) { expected[0] } + expected.last(), elements)
        }
    }

    @Test
    fun rawFloatPayloadsSurviveExecutionAndNormalizeOnlyForPortableSnapshots() {
        val f32 = GcArrayElements(StorageType.Value(ValType.F32), 2)
        val f64 = GcArrayElements(StorageType.Value(ValType.F64), 2)
        val stack = RuntimeValueStack()
        stack.addLastF32(Float.fromBits(0x7fc0_1234))
        f32.popFrom(0, stack)
        stack.addLastF64(Double.fromBits(0x7ff8_1234_5678_9abc))
        f64.popFrom(0, stack)
        f32[1] = Value.F32(-0f)
        f64[1] = Value.F64(-0.0)
        f32.pushTo(0, stack, false)
        f64.pushTo(0, stack, false)
        assertEquals(0x7ff8_1234_5678_9abc, stack.removeLastF64().toRawBits())
        assertEquals(0x7fc0_1234, stack.removeLastF32().toRawBits())
        val raw = ByteArray(24)
        f32.writeSnapshotBytes(raw, 0)
        f64.writeSnapshotBytes(raw, 8)
        f32.readBytes(raw, 0, 0, 2, canonicalize = false)
        f64.readBytes(raw, 8, 0, 2, canonicalize = false)
        assertEquals(CANONICAL_NAN_F32, f32[0].asF32().toRawBits())
        assertEquals(CANONICAL_NAN_F64, f64[0].asF64().toRawBits())
        assertEquals(Int.MIN_VALUE, f32[1].asF32().toRawBits())
        assertEquals(Long.MIN_VALUE, f64[1].asF64().toRawBits())
        raw[0] = 1
        raw[8] = 1
        f32.readBytes(raw, 0, 0, 2, canonicalize = true)
        f64.readBytes(raw, 8, 0, 2, canonicalize = true)
        assertEquals(CANONICAL_NAN_F32, f32[0].asF32().toRawBits())
        assertEquals(CANONICAL_NAN_F64, f64[0].asF64().toRawBits())
    }

    @Test
    fun mixedStructsShareOnlyTheirLayoutAndPackedReadsExtendCorrectly() {
        val type = StructType((kinds + StorageType.Value(AnyRefType)).map { FieldType(it, Mutability.VAR) })
        val a = GcStructFields(type)
        val b = GcStructFields(type)
        assertSame(a.layout, b.layout)
        assertContentEquals(intArrayOf(7), a.layout.referenceIndices)
        val vector = ByteArray(16) { (it - 8).toByte() }
        val stack = RuntimeValueStack()
        val inputs = listOf(
            Value.I32(-129), Value.I32(0x180fe), Value.I32(Int.MIN_VALUE), Value.I64(Long.MIN_VALUE),
            Value.F32(-1.25f), Value.F64(-0.0), Value.V128(vector), Value.Ref.I31(-2),
        )
        inputs.forEachIndexed { index, value ->
            stack.addLast(value)
            a.popFrom(index, stack)
            a.pushTo(index, stack, signed = false)
            assertEquals(when (index) {
                0 -> Value.I32(127)
                1 -> Value.I32(0x80fe)
                else -> value
            }, stack.removeLast())
        }
        a[0] = Value.I32(-1)
        a.pushTo(0, stack, signed = true)
        assertEquals(-1, stack.removeLastI32())
        a.pushTo(1, stack, signed = true)
        assertEquals(0x80fe.toShort().toInt(), stack.removeLastI32())
        assertEquals(Value.I32(0), b[0])
        val original = vector.copyOf()
        vector.fill(0)
        (a[6] as Value.V128).bytes.fill(0)
        assertContentEquals(original, (a[6] as Value.V128).bytes)
        assertFailsWith<SnapshotFormatException> { a.restoreSlot(0, Value.I32(256)) }
        assertFailsWith<SnapshotFormatException> { a.restoreSlot(7, Value.I32(0)) }
    }
}
