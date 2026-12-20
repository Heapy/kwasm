package io.heapy.kwasm

import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.LimitExceeded
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleDecoder
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Table
import io.heapy.kwasm.binary.TableType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class AddressWidthTest {
    @Test
    fun addressWidthViolationsAreInvalidEvenWithStricterAllocationLimits() {
        val overflow = UInt.MAX_VALUE.toULong() + 1u
        fun module(limits: Limits) = ModuleBuilder().apply {
            tables += Table(TableType(FuncRefType, limits))
        }.build(ByteArray(0))
        for (limit in listOf(Limits(overflow, null), Limits(0u, overflow))) {
            assertFailsWith<InvalidModule> { ModuleValidator.validate(module(limit)) }
            assertFailsWith<LimitExceeded> {
                ModuleValidator.validate(module(limit.copy(indexType = IndexType.I64)))
            }
        }
    }

    @Test
    fun tableImportsRequireAnExactIndexWidthInBothLinkPaths() {
        for (index in IndexType.entries) {
            val table = TableInstance(TableType(FuncRefType, Limits(2u, 3u, indexType = index)))
            val other = if (index == IndexType.I64) IndexType.I32 else IndexType.I64
            checkLink(table, Limits(1u, null, indexType = index))
            rejectLink(table, Limits(1u, null, indexType = other))
            rejectLink(table, Limits(2u, 3u, indexType = other))
        }
    }

    @Test
    fun tableMatchingRetainsTheDeclaredMaximumAboveBackingArrayCapacity() {
        for (index in IndexType.entries) {
            val max = UInt.MAX_VALUE.toULong()
            val table = TableInstance(TableType(FuncRefType, Limits(0uL, max, indexType = index)))
            assertEquals(Int.MAX_VALUE, table.max)
            checkLink(table, Limits(0uL, max, indexType = index))
            rejectLink(table, Limits(0uL, max - 1u, indexType = index))
            rejectLink(table, Limits(0uL, Int.MAX_VALUE.toULong(), indexType = index))
        }
    }

    @Test
    fun unsignedTableLimitsAreOptInAndDoNotRelaxOrdinaryValidation() {
        // (module (table i64 0 0xffff_ffff_ffff_ffff funcref))
        val bytes = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0, 4, 14, 1, 0x70, 5, 0) +
            ByteArray(9) { -1 } + byteArrayOf(1)
        val signed = ModuleValidationLimits(maxTableElements = Long.MAX_VALUE)
        assertFailsWith<LimitExceeded> { Module.decode(bytes) }
        assertFailsWith<LimitExceeded> { Module.decode(bytes, signed) }
        assertFailsWith<LimitExceeded> { ModuleDecoder(ByteReader(bytes)).decodeWithTableLimit(ULong.MAX_VALUE - 1u) }
        val module = ModuleDecoder(ByteReader(bytes)).decodeWithTableLimit(ULong.MAX_VALUE)
        assertEquals(ULong.MAX_VALUE, module.tables.single().type.limits.max)
        val table = Instance(module).tables.single()
        assertEquals(0, table.size)
        rejectLink(table, Limits(0uL, Long.MAX_VALUE.toULong(), indexType = IndexType.I64))
        assertFailsWith<LimitExceeded> { ModuleValidator.validate(module, signed) }
    }

    @Test
    fun memory64ChecksBothEndpointsIndependentlyOfHostLimits() {
        val maxPages = 1uL shl 48
        fun validate(min: ULong, max: ULong?, ceiling: Long = Long.MAX_VALUE) {
            val module = ModuleBuilder().apply {
                memories += Memory(MemoryType(Limits(min, max, indexType = IndexType.I64)))
            }.build(ByteArray(0))
            ModuleValidator.validate(module, ModuleValidationLimits(maxMemoryPages = ceiling))
        }
        validate(maxPages, null)
        validate(0uL, maxPages)
        assertFailsWith<InvalidModule> { validate(maxPages + 1uL, null) }
        // A normative address-space violation has the same diagnosis under the default host limit.
        assertFailsWith<InvalidModule> { validate(maxPages + 1uL, null, ceiling = 65_536) }
        assertFailsWith<InvalidModule> { validate(0uL, maxPages + 1uL) }
        assertFailsWith<LimitExceeded> { validate(0uL, maxPages, ceiling = 65_536) }
    }

    private fun importing(limits: Limits): Module = ModuleBuilder().apply {
        imports += Import("m", "t", ImportDesc.Table(TableType(FuncRefType, limits)))
    }.build(ByteArray(0)).also {
        ModuleValidator.validate(it, ModuleValidationLimits(maxTableElements = Long.MAX_VALUE))
    }

    private fun checkLink(table: TableInstance, limits: Limits) {
        val module = importing(limits)
        val linker = Linker().defineTable("m", "t", table)
        val store = Store()
        assertSame(table, linker.instantiate(module, store).tables.single())
        val direct = Instance(store, module, ResolvedImports(tables = listOf(table)))
        assertSame(table, direct.tables.single())
    }

    private fun rejectLink(table: TableInstance, limits: Limits) {
        val module = importing(limits)
        val linker = Linker().defineTable("m", "t", table)
        assertFailsWith<LinkException> { linker.instantiate(module) }
        assertFailsWith<LinkException> { Instance(Store(), module, ResolvedImports(tables = listOf(table))) }
    }
}
