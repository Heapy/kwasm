package io.heapy.kwasm.snapshot

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeFrameSnapshot
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimePendingImportSnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.externalizeAny
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SnapshotValuePathsTest {
    private val store = Store(StoreConfig(canonicalizeNaNs = true))
    private val instance = Instance(
        store, Module.decode(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)), ResolvedImports(),
    )

    private fun encode(
        values: List<Value>,
        locals: List<Value> = emptyList(),
        pending: RuntimePendingImportSnapshot? = null,
        hooks: SnapshotHooks? = null,
    ): ByteArray {
        val frames = if (locals.isEmpty()) emptyList() else listOf(RuntimeFrameSnapshot(0, locals, 0, emptyList()))
        val state = RuntimeStoreSnapshot(
            RuntimeInstanceSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            values, frames, pending, 0, 1,
        )
        return SnapshotBinary.encode(instance, store, state, hooks, SnapshotLimits(), preCapturedHostStates = emptyList())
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
        val invalid = assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(bytes, null, SnapshotLimits())
        }
        assertContains(invalid.message.orEmpty(), "value stack slot 1 has invalid function index -2")
    }

    private fun operandBytes(vararg value: Byte): ByteArray {
        val template = encode(listOf(Value.I32(0)))
        val section = sectionPayloadOffset(template, 5)
        val start = section + 4
        require(value.size < 252)
        template[10] = (template[10].toInt() or 0x40).toByte() // converted references
        // Replace the one i32 and update the section's little-endian length.
        template[section - 8] = (4 + value.size).toByte()
        return template.copyOf(start) + value + template.copyOfRange(start + 5, template.size)
    }

    @Test
    fun convertedExternPayloadMustBeAnOpaqueNonNullReference() {
        for (invalid in listOf(
            byteArrayOf(6, 0), byteArrayOf(8, 0), byteArrayOf(5, 0, 0, 0, 0),
            byteArrayOf(9, 0), byteArrayOf(10, 0), byteArrayOf(7, 42, 0, 0, 0),
            byteArrayOf(11, 6, 0), byteArrayOf(12, 42, 0, 0, 0), byteArrayOf(0, 1, 0, 0, 0),
        )) {
            val failure = assertFailsWith<SnapshotFormatException>(invalid.contentToString()) {
                SnapshotBinary.decode(operandBytes(11, *invalid), null, SnapshotLimits())
            }
            assertContains(failure.message.orEmpty(), "value stack slot 0 converted externref")
        }
    }

    @Test
    fun rejectNestedConversionBeforeReadingAnotherPayload() {
        val failure = assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(operandBytes(11, 11), null, SnapshotLimits(maxReferenceNesting = Int.MAX_VALUE))
        }
        assertContains(failure.message.orEmpty(), "value stack slot 0 converted externref has invalid tag 11")
    }

    @Test
    fun featureBitsMustAgreeWithActualNonNullValuesAndExecutionState() {
        val hooks = object : SnapshotHooks {
            override fun externalizeExternRef(handle: Int) = byteArrayOf(handle.toByte())
            override fun rehydrateExternRef(key: ByteArray) = key.single().toInt()
        }
        val converted = Value.Ref.AnyExtern(Value.Ref.Host(7))
        val full = encode(listOf(converted), pending = RuntimePendingImportSnapshot(0, emptyList()), hooks = hooks)
        val empty = encode(emptyList())
        val plain = encode(listOf(Value.NULL_EXTERN, Value.Ref.Host(null), Value.Ref.Extern(8)), hooks = hooks)
        assertEquals(listOf(converted), SnapshotBinary.decode(full, hooks, SnapshotLimits()).state.valueStack())
        assertEquals(3, SnapshotBinary.decode(plain, hooks, SnapshotLimits()).state.valueStack().size)
        for ((bytes, flags) in listOf(
            full to listOf(1, 2, 3, 5, 6), empty to listOf(1, 2, 3, 5, 6), plain to listOf(2, 3, 5, 6),
        )) {
            for (bit in flags) {
                val changed = bytes.copyOf()
                changed[10] = (changed[10].toInt() xor (1 shl bit)).toByte()
                val failure = assertFailsWith<SnapshotFormatException>("flag bit $bit") {
                    SnapshotBinary.decode(changed, hooks, SnapshotLimits())
                }
                assertContains(failure.message.orEmpty(), "feature flag")
            }
        }
    }

    @Test
    fun convertedHostKeyCannotMasqueradeAsABoxedGuest() {
        val box = Value.Ref.I31(3).externalizeAny() as Value.Ref.Host
        val hooks = object : SnapshotHooks {
            override fun externalizeExternRef(handle: Int) = byteArrayOf(handle.toByte())
            override fun rehydrateExternRef(key: ByteArray): Int? = null
            override fun rehydrateHostExternRef(key: ByteArray): Any? = box.value
        }
        val input = encode(listOf(Value.Ref.AnyExtern(Value.Ref.Host(7))), hooks = hooks)
        val failure = assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(input, hooks, SnapshotLimits())
        }
        assertContains(failure.message.orEmpty(), "value stack slot 0 converted externref")
    }

    @Test
    fun numericValuesKeepSignsAndNaNPayloads() {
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
        assertEquals(0xffc1_2345u.toInt(), (decoded[4] as Value.F32).v.toRawBits())
        assertEquals(0x7ff8_1234_5678_9090L, (decoded[5] as Value.F64).v.toRawBits())
    }
}
