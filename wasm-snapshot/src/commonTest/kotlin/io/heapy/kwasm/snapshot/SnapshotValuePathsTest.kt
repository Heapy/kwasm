package io.heapy.kwasm.snapshot

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeFrameSnapshot
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SnapshotValuePathsTest {
    private val store = Store(StoreConfig(canonicalizeNaNs = true))
    private val instance = Instance(
        store, Module.decode(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)), ResolvedImports(),
    )

    private fun encode(values: List<Value>, locals: List<Value> = emptyList()): ByteArray {
        val frames = if (locals.isEmpty()) emptyList() else listOf(RuntimeFrameSnapshot(0, locals, 0, emptyList()))
        val state = RuntimeStoreSnapshot(
            RuntimeInstanceSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            values, frames, null, 0, 1,
        )
        return SnapshotBinary.encode(instance, store, state, null, SnapshotLimits(), preCapturedHostStates = emptyList())
    }

    @Test
    fun truncationKeepsTheExactOperandAndBytePosition() {
        val bytes = encode(listOf(Value.I32(1), Value.I32(2)))
        val tag = sectionPayloadOffset(bytes, 5) + 4 + 5
        for ((key, description) in listOf(1 to "i64", 3 to "f64", 4 to "v128")) {
            bytes[tag] = key.toByte()
            val failure = assertFailsWith<SnapshotFormatException> {
                SnapshotBinary.decode(bytes, null, SnapshotLimits())
            }
            assertContains(failure.message.orEmpty(), "truncated value stack slot 1 $description at byte ${tag + 1}")
        }
        bytes[tag] = 127
        val unknown = assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(bytes, null, SnapshotLimits())
        }
        assertContains(unknown.message.orEmpty(), "value stack slot 1 has unknown value tag 127")
    }

    @Test
    fun graphAndWriterErrorsKeepTheirLocalIndex() {
        for ((invalid, reason) in listOf(
            Value.Ref.Func(12) to "refers to unknown function 12",
            Value.V128(ByteArray(15)) to "has a v128 payload of 15 bytes",
        )) {
            val error = assertFailsWith<SnapshotStateException> {
                encode(emptyList(), listOf(Value.I64(1), Value.NULL_FUNC, invalid))
            }
            assertContains(error.message.orEmpty(), "frame 0 local 2 $reason")
        }
    }

    @Test
    fun onlyMinusOneIsTheNullFunctionSentinel() {
        val bytes = encode(listOf(Value.NULL_FUNC, Value.NULL_FUNC))
        val index = sectionPayloadOffset(bytes, 5) + 4 + 5 + 1
        bytes[index] = 0xfe.toByte()
        val decoded = SnapshotBinary.decode(bytes, null, SnapshotLimits()).state.valueStack()
        assertEquals(listOf(Value.NULL_FUNC, Value.Ref.Func(-2)), decoded)
        val invalid = assertFailsWith<SnapshotStateException> { encode(decoded) }
        assertContains(invalid.message.orEmpty(), "value stack slot 1 refers to unknown function -2")
    }

    @Test
    fun numericValuesKeepSignsAndCanonicalizeNaNs() {
        val values = listOf(
            Value.I32(Int.MIN_VALUE), Value.I64(Long.MIN_VALUE), Value.F32(-0.0f), Value.F64(-0.0),
            Value.F32(Float.fromBits(0xffc1_2345u.toInt())), Value.F64(Double.fromBits(0x7ff8_1234_5678_9090L)),
            Value.NULL_FUNC, Value.Ref.I31(-1),
        )
        val decoded = SnapshotBinary.decode(encode(values), null, SnapshotLimits()).state.valueStack()
        assertEquals(values.size, decoded.size)
        assertEquals(values.take(2), decoded.take(2))
        assertEquals(values.takeLast(2), decoded.takeLast(2))
        assertEquals(Int.MIN_VALUE, (decoded[2] as Value.F32).v.toRawBits())
        assertEquals(Long.MIN_VALUE, (decoded[3] as Value.F64).v.toRawBits())
        assertEquals(0x7fc0_0000, (decoded[4] as Value.F32).v.toRawBits())
        assertEquals(0x7ff8_0000_0000_0000L, (decoded[5] as Value.F64).v.toRawBits())
    }
}
