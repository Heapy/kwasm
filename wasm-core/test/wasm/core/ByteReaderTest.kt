package io.heapy.kwasm

import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.CustomSection
import io.heapy.kwasm.binary.LimitExceeded
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleDecoder
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.WasmDecodeException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ByteReaderTest {
    private val header = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)

    @Test
    fun aModuleInANestedReaderUsesOnlyItsOwnBytesAndLimit() {
        val input = byteArrayOf(77, 78, 79) + header + byteArrayOf(80)
        val outer = ByteReader(input, 100)
        input.fill(0)
        assertEquals(77, outer.readByte())
        val inner = outer.readReader(10)
        inner.readBytes(2).fill(0)
        val exact = ModuleValidationLimits(maxModuleSizeBytes = 8)
        val module = ModuleDecoder(inner, exact).decode()
        assertContentEquals(header, module.encodedBytes())
        assertContentEquals(Module.decode(header).encodedSha256(), module.encodedSha256())
        assertTrue(inner.isEof())
        assertEquals(111, inner.absolutePosition)
        assertEquals(80, outer.readByte())
        assertTrue(outer.isEof())
        assertEquals(8L, assertFailsWith<LimitExceeded> {
            Module.decode(header, exact.copy(maxModuleSizeBytes = 7))
        }.actual)
    }

    @Test
    fun customPayloadsInFullAndNestedModulesHaveBoundedIndependentCursors() {
        val sections = byteArrayOf(
            0, 4, 1, 120, -1, -128,
            0, 9, 4, 110, 97, 109, 101, 0, 2, 1, 65,
            0, 2, 1, 120,
        )
        val bytes = header + sections
        val envelope = ByteReader(byteArrayOf(123, 124) + bytes + byteArrayOf(125), baseOffset = 100)
        envelope.readByte()
        val inner = envelope.readReader(bytes.size + 1)
        inner.readByte()
        val direct = Module.decode(bytes)
        val nested = ModuleDecoder(inner).decode()
        val equivalent = listOf(
            CustomSection("x", byteArrayOf(-1, -128)),
            CustomSection("name", byteArrayOf(0, 2, 1, 65)),
            CustomSection("x", byteArrayOf()),
        )
        bytes.fill(0)
        for (module in listOf(direct, nested)) {
            assertContentEquals(header + sections, module.encodedBytes())
            assertEquals(equivalent, module.customSections)
            assertEquals(equivalent.hashCode(), module.customSections.hashCode())
            val (first, names, empty) = module.customSections
            assertNotEquals(first, empty)
            assertNotEquals(first, CustomSection("x", byteArrayOf(-1, 127)))
            assertNotEquals(first, CustomSection("y", first.bytes))
            assertTrue(empty.payload.reader().isEof())
            val cursor = names.payload.reader()
            assertEquals(0, cursor.readByte())
            names.bytes.fill(0)
            assertEquals("A", module.nameSection?.moduleName)
            assertContentEquals(byteArrayOf(2, 1, 65), cursor.readBytes(3))
            assertFailsWith<WasmDecodeException> { cursor.readByte() }
            assertEquals(equivalent, module.customSections)
        }
        assertEquals(125, envelope.readByte())
    }

    @Test
    fun prefixedModulesReportAbsoluteHeaderPositions() {
        for (error in listOf(0, 4)) {
            val invalid = header.copyOf().apply { this[error] = -1 }
            val reader = ByteReader(byteArrayOf(1, 2, 3) + invalid, 123)
            reader.readBytes(3)
            assertEquals(126 + error, assertFailsWith<WasmDecodeException> {
                ModuleDecoder(reader).decode()
            }.offset)
        }
    }

    @Test
    fun childrenHaveIndependentPositionsAndCannotReadTheirSiblings() {
        val outer = ByteReader(ByteArray(16) { it.toByte() }, 500)
        val header = outer.readReader(3)
        val payload = outer.readReader(12)
        val empty = outer.readReader(0)
        assertEquals(515, empty.absolutePosition)
        assertTrue(empty.isEof())
        assertEquals(3, header.size)
        assertEquals(0, header.pos)
        assertEquals(500, assertFailsWith<WasmDecodeException> { header.readU32Le() }.offset)
        assertEquals(500, assertFailsWith<WasmDecodeException> { header.readF64() }.offset)
        for (invalid in listOf(-1, 4, Int.MAX_VALUE)) {
            assertFailsWith<WasmDecodeException> { header.readReader(invalid) }
            assertFailsWith<WasmDecodeException> { header.readBytes(invalid) }
        }
        assertEquals(0, header.pos)
        assertEquals(3, payload.readReader(1).readByte())
        assertEquals(504, payload.absolutePosition)
        val nested = payload.readReader(4)
        assertEquals(0x07060504u, nested.readU32Le())
        assertEquals(508, assertFailsWith<WasmDecodeException> { nested.peekByte() }.offset)
        assertEquals(508, assertFailsWith<WasmDecodeException> { nested.readByte() }.offset)
        assertEquals(7, payload.remaining)
        assertFailsWith<WasmDecodeException> { payload.readF64() }
        assertEquals(7, payload.remaining)
        assertContentEquals(byteArrayOf(0, 1, 2), header.readBytes(3))
        assertEquals(15, outer.readByte())
    }

    @Test
    fun scalarReadsPreserveRawBitsAcrossUnalignedRanges() {
        val bytes = byteArrayOf(0, 0x34, 0x12, 0xc0.toByte(), -1, 1, 2, 3, 4, 5, 6, 0xf8.toByte(), -1, 0)
        val parent = ByteReader(bytes)
        parent.readByte()
        val block = parent.readReader(12)
        assertEquals(0xffc01234u.toInt(), block.readF32().toRawBits())
        assertEquals(0xfff8060504030201uL.toLong(), block.readF64().toRawBits())
        assertTrue(block.isEof())
        assertEquals(1, parent.remaining)
    }

    @Test
    fun nameValidationStopsAtTheLengthPrefixEvenWhenContinuationBytesFollow() {
        val name = "a\u0000π界😀"
        val bytes = name.encodeToByteArray()
        val reader = ByteReader(byteArrayOf(9, bytes.size.toByte()) + bytes + byteArrayOf(0), 50)
        reader.readByte()
        assertEquals(name, reader.readReader(bytes.size + 1).readName())
        assertEquals("", reader.readName())
        val inputs = listOf(
            byteArrayOf(1, 0xc2.toByte(), 0x80.toByte()) to 2,
            byteArrayOf(2, 0xe2.toByte(), 0x82.toByte(), 0xac.toByte()) to 3,
            byteArrayOf(3, 0xed.toByte(), 0xa0.toByte(), 0x80.toByte()) to 1,
            byteArrayOf(2, 0xc2.toByte(), 0x41) to 2,
            byteArrayOf(2, 0xc0.toByte(), 0x80.toByte()) to 1,
        )
        for ((input, offset) in inputs) {
            val source = ByteReader(byteArrayOf(1, 2) + input + byteArrayOf(0), 200)
            source.readBytes(2)
            val child = source.readReader(input.size)
            assertEquals(202 + offset, assertFailsWith<WasmDecodeException> { child.readName() }.offset)
        }
    }
}
