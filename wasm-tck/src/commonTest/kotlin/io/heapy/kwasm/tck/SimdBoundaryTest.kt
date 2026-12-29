package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.wat.WatException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class SimdBoundaryTest {
    private fun decode(wat: String): Module = Module.decode(WatComposer.compose(wat))

    private val a = Value.V128("88776655443322110100807f00000080".hexToByteArray())
    private val b = Value.V128("ffffffffffffffff010000000000f07f".hexToByteArray())

    @Test
    fun vectorIsOneSlotAcrossSelectBranchesTypedTailCallsAndGc(): Unit = runBlocking {
        val module = decode("""
            (module
              (type (func (param v128 v128) (result v128 v128)))
              (type (struct (field (mut v128))))
              (type (array (mut v128)))
              (global (mut v128) (v128.const i64x2 0 0))
              (elem declare func 0)
              (func (type 0) (local v128)
                local.get 0 global.set 0
                (block (result v128)
                  local.get 1 local.get 2 i32.const 1 select
                  br 0)
                global.get 0)
              (func (export "tail") (type 0)
                local.get 0 local.get 1 ref.func 0 return_call_ref 0)
              (func (export "ref") (type 0)
                local.get 0 local.get 1 ref.func 0 call_ref 0)
              (func (export "direct") (type 0) local.get 0 local.get 1 return_call 0)
              (func (export "gc") (type 0)
                (local (ref 1) (ref 2))
                (local.set 2 (struct.new_default 1))
                (local.set 3 (array.new_default 2 (i32.const 2)))
                (struct.set 1 0 (local.get 2) (local.get 0))
                (array.set 2 (local.get 3) (i32.const 1) (local.get 1))
                (array.get 2 (local.get 3) (i32.const 1))
                (struct.get 1 0 (local.get 2)))
              (func (export "one") (result v128) (local v128) local.get 0))
        """)
        val store = Store(StoreConfig(canonicalizeNaNs = true))
        try {
            val guest = Instance(store, module, ResolvedImports())
            for (name in listOf("tail", "ref", "direct", "gc")) {
                assertEquals(listOf(b, a), guest.invoke(name, listOf(a, b)), name)
            }
        } finally {
            store.cancel()
        }
        val single = Store(StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 1)))
        try {
            val guest = Instance(single, module, ResolvedImports())
            assertEquals(listOf(Value.V128(ByteArray(16))), guest.invoke("one"))
        } finally {
            single.cancel()
        }
    }

    @Test
    fun eachMemoryWidthChecksTheEntireRangeBeforeWriting(): Unit = runBlocking {
        for (op in SimdOperator.entries.filter { it.memoryBytes > 0 }) {
            val width = op.memoryBytes
            val vector = if (op.inputs.isEmpty()) "" else "local.get 1"
            val index = if (op.laneCount == 0) "" else " ${op.laneCount - 1}"
            val result = if (op.result == ValType.V128) "(result v128)" else ""
            fun module(align: Int, offset: String) = decode("""
                (module (memory 1) (memory i64 1)
                  (func (export "access") (param i64 v128) $result
                    local.get 0 $vector ${op.mnemonic} 1 offset=$offset align=$align$index))
            """)
            assertFailsWith<InvalidModule>(op.mnemonic) { module(width * 2, "0") }
            val store = Store()
            try {
                for (offset in listOf("1", "18446744073709551615")) {
                    val guest = Instance(store, module(1, offset), ResolvedImports())
                    val memory = guest.memories[1]
                    memory.store(65520, b.bytes)
                    memory.store(3, a.bytes)
                    suspend fun access(address: Long) = guest.invoke("access", listOf(Value.I64(address), a))
                    if (offset == "1") {
                        access(2)
                        access(65535L - width)
                    }
                    val before = memory.load(0, 65536)
                    val invalid = if (offset == "1") listOf(65536L - width, -1L) else listOf(1L, 3L)
                    for (address in invalid) {
                        val trap = assertFailsWith<WasmTrap>(op.mnemonic) { access(address) }
                        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
                        assertContentEquals(before, memory.load(0, 65536))
                    }
                    assertContentEquals(ByteArray(16), guest.memories[0].load(65520, 16))
                    if (result.isEmpty() && offset == "1") {
                        assertContentEquals(a.bytes.copyOfRange(16 - width, 16), memory.load(65536L - width, width))
                    }
                }
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun immediateConstraintsApplyEvenInUnreachableCode() {
        for (op in SimdOperator.entries.filter { it.laneCount > 0 }) {
            val invalid = "(module (memory 1) (func unreachable ${op.mnemonic} ${op.laneCount} drop))"
            assertFailsWith<InvalidModule>(op.mnemonic) {
                Module.decode(WatComposer.compose(invalid), features = ModuleFeatures(halfPrecision = op.halfPrecision))
            }
            assertFailsWith<WatException>(op.mnemonic) { decode(invalid.replace(" ${op.laneCount} drop", " 256 drop")) }
        }
        val indices = (0..14).joinToString(" ")
        fun shuffle(last: Int) = "(module (func unreachable i8x16.shuffle $indices $last drop))"
        decode(shuffle(31))
        assertFailsWith<InvalidModule> { decode(shuffle(32)) }
        assertFailsWith<WatException> { decode(shuffle(256)) }
        assertFailsWith<InvalidModule> { decode("(module (func unreachable i32.const 0 i32x4.add drop))") }
        assertFailsWith<InvalidModule> { decode("(module (memory 1) (func unreachable v128.load offset=4294967296 drop))") }
        assertFailsWith<InvalidModule> { decode("(module (global v128 (i32x4.splat (i32.const 0))))") }
    }

    @Test
    fun swizzleZeroesOutOfRangeIndicesAndBitOperationsKeepNanBits(): Unit = runBlocking {
        val module = decode("""
            (module
              (func (export "test") (param v128) (result v128 v128 v128 v128)
                local.get 0 v128.const i8x16 0 15 16 17 31 32 127 128 255 12 6 3 1 9 2 4 i8x16.swizzle
                local.get 0 local.get 0 f32x4.pmin
                local.get 0 f32x4.neg f32x4.neg
                local.get 0 local.get 0 f32x4.add))
        """)
        val store = Store(StoreConfig(canonicalizeNaNs = true))
        try {
            val values = Instance(store, module, ResolvedImports()).invoke("test", listOf(a))
            assertContentEquals("88800000000000000000225577006644".hexToByteArray(), (values[0] as Value.V128).bytes)
            assertEquals(a, values[1])
            assertEquals(a, values[2])
            assertContentEquals("0000c07f00000080".hexToByteArray(), (values[3] as Value.V128).bytes.copyOfRange(8, 16))
        } finally {
            store.cancel()
        }
    }
}
