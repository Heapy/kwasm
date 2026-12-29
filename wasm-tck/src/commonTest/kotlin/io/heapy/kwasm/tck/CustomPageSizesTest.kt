package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.ExecutionTrap
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstantiationFailure
import io.heapy.kwasm.LinkException
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.LimitExceeded
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.wat.WatException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class CustomPageSizesTest {
    private val features = ModuleFeatures(customPageSizes = true)

    private fun module(fields: String): Module =
        Module.decode(WatComposer.compose("(module $fields)"), features = features)

    @Test
    fun wireEncodingAndValidationAreIndependent() {
        // wasm-tools 1.264.0 parse
        val binary = "0061736d01000000050802090104000c0210".hexToByteArray()
        assertContentEquals(binary, WatComposer.compose("(module (memory 1 4 (pagesize 1)) (memory i64 2 (pagesize 65536)))"))
        val decoded = Module.decode(binary, features = features)
        assertEquals(listOf(1uL, 65_536uL), decoded.memories.map { it.type.pageSize })
        assertEquals("custom-page-sizes", assertFailsWith<UnsupportedFeature> { Module.decode(binary) }.feature)
        assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(module("(memory 0 (pagesize 65536))")) }
        val invalid = binary.copyOf()
        for (exponent in listOf(1, 15, 17, 32, 63)) {
            invalid[invalid.lastIndex] = exponent.toByte()
            assertFailsWith<InvalidModule> { Module.decode(invalid, features = features) }
        }
        for (exponent in listOf(64, 65, 127, 128)) {
            invalid[invalid.lastIndex] = exponent.toByte()
            assertFailsWith<WasmDecodeException> { Module.decode(invalid, features = features) }
        }
        for (size in listOf("0", "7", "-1", "4294967296", "1 2")) {
            assertFailsWith<WatException>(size) { module("(memory 1 (pagesize $size))") }
        }
        // Bit 3 is still reserved for table limits.
        assertFailsWith<WasmDecodeException> {
            Module.decode("0061736d0100000004050170080000".hexToByteArray(), features = features)
        }
    }

    @Test
    fun declarationCeilingAndBackendNeverWrap() {
        fun capped(module: Module, bytes: Long) =
            ModuleValidator.validate(module, ModuleValidationLimits(maxMemoryBytes = bytes), features)
        val mixed = module("(memory 1 3 (pagesize 1)) (memory 1)")
        capped(mixed, 65_536)
        assertFailsWith<LimitExceeded> { capped(mixed, 65_535) }
        assertFailsWith<LimitExceeded> { capped(module("(memory 1 3 (pagesize 1))"), 2) }
        for (field in listOf("(memory i64 0xffffffffffffffff (pagesize 1))", "(memory i64 0x1000000000000)")) {
            val large = module(field)
            assertFailsWith<LimitExceeded> { capped(large, Long.MAX_VALUE) }
            val store = Store()
            try {
                assertFailsWith<InstantiationFailure> { Instance(store, large, ResolvedImports()) }
                assertEquals(0L, store.storageStats().memoryBytes)
            } finally {
                store.cancel()
            }
        }
        assertFailsWith<InvalidModule> { module("(memory 0 4294967296 (pagesize 1))") }
        assertFailsWith<InvalidModule> { module("(memory i64 0 281474976710657 (pagesize 65536))") }
    }

    @Test
    fun oneStoreChargesEachDistinctByteOnce() {
        val guest = module("""
            (import "m" "x" (memory 1 (pagesize 1)))
            (import "m" "y" (memory 1 (pagesize 1)))
            (memory 1)
        """)
        val small = MemoryInstance(MemoryType(Limits(1u, null), 1uL))
        fun imports(memory: MemoryInstance) = ResolvedImports(memories = listOf(memory, memory))
        fun store(bytes: Long) = Store(StoreConfig(limits = ExecutionLimits(maxMemoryBytes = bytes)))
        val short = store(65_536)
        val exact = store(65_538)
        try {
            assertFailsWith<InstantiationFailure> { Instance(short, guest, imports(small)) }
            assertEquals(0L, short.storageStats().memoryBytes)
            assertFailsWith<LinkException> { Instance(exact, guest, imports(MemoryInstance(MemoryType(Limits(1u, null))))) }
            val instance = Instance(exact, guest, imports(small))
            assertSame(small, instance.memories[1])
            assertEquals(65_537L, exact.storageStats().memoryBytes)
            assertEquals(-1L, instance.memories.last().grow(1))
            assertEquals(1L, small.grow(1))
            assertEquals(65_538L, exact.storageStats().memoryBytes)
            assertEquals(-1L, small.grow(1))
            assertEquals(2uL, small.sizeInPages)
        } finally {
            short.cancel()
            exact.cancel()
        }
    }

    @Test
    fun bothAddressWidthsUseGuestUnitsAndBulkCopiesUseBytes(): Unit = runBlocking {
        val module = module("""
            (memory 1)
            (memory i64 3 4 (pagesize 1))
            (data (i32.const 65534) "ab")
            (func (export "copy") (result i64 i64 i32 i64 i32)
              i32.const 1 i64.const 1 i32.const 2 memory.copy 0 1
              i64.const 1 i32.const 65534 i32.const 2 memory.copy 1 0
              i64.const 1 memory.grow 1
              memory.size 1
              i64.const 3 i32.load8_u 1
              i64.const 1 memory.grow 1
              i64.const 1 i32.load16_u 1)
        """)
        for (mode in CorpusMode.entries) {
            val store = mode.store()
            try {
                val guest = Instance(store, module, ResolvedImports())
                val small = guest.memories[1]
                small.store(1, "xy".encodeToByteArray())
                assertEquals(
                    listOf(Value.I64(3), Value.I64(4), Value.I32(0), Value.I64(-1), Value.I32(0x6261)),
                    guest.invoke("copy", emptyList()),
                )
                assertContentEquals("xy".encodeToByteArray(), guest.memories.first().load(1, 2))
                assertEquals(4L, small.byteSize)
                assertFailsWith<ExecutionTrap> { small.loadByte(4) }
            } finally {
                store.cancel()
            }
        }
    }
}
