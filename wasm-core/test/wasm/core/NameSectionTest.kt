package io.heapy.kwasm

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.NameSection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class NameSectionTest {
    private fun name(value: String): ByteArray {
        val bytes = value.encodeToByteArray()
        require(bytes.size < 128)
        return byteArrayOf(bytes.size.toByte()) + bytes
    }

    private fun section(id: Int, bytes: ByteArray): ByteArray {
        require(bytes.size < 128)
        return byteArrayOf(id.toByte(), bytes.size.toByte()) + bytes
    }

    private fun trapModule(payload: ByteArray): Module = Module.decode(
        byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0) +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(2, 0, 0)) +
            section(7, byteArrayOf(1) + name("run") + byteArrayOf(0, 1)) +
            // run calls the first function, which executes unreachable.
            section(10, byteArrayOf(2, 5, 1, 2, 0x7f, 0, 0x0b, 6, 1, 2, 0x7f, 0x10, 0, 0x0b)) +
            section(0, name("name") + payload),
    )

    private val moduleName = section(0, name("δοκιμή"))
    private val functions = section(1, byteArrayOf(2, 0) + name("fail") + byteArrayOf(1) + name("outer"))
    private val localMap = byteArrayOf(2, 0) + name("x") + byteArrayOf(1) + name("x")
    private val locals = section(2, byteArrayOf(2, 0) + localMap + byteArrayOf(1) + localMap)

    @Test
    fun validNamesSurviveUnknownSubsectionsAndAppearInTheGuestTrace(): Unit = runBlocking {
        val module = trapModule(moduleName + functions + locals + section(99, byteArrayOf(-1)))
        val names = assertNotNull(module.nameSection)
        assertEquals("δοκιμή", names.moduleName)
        assertEquals(mapOf(0 to "fail", 1 to "outer"), names.functionNames)
        assertEquals(mapOf(0 to "x", 1 to "x"), names.localNames[1])
        val trap = assertFailsWith<WasmTrap> { Instance(module).invoke("run") }
        assertEquals(TrapKind.UNREACHABLE, trap.kind)
        assertEquals("fail", trap.functionName)
        assertEquals(listOf("fail", "outer"), trap.guestStack.map { it.functionName })
    }

    @Test
    fun consumesAllTwelveNameSubsectionsFromWasmTools(): Unit = runBlocking {
        // wasm-tools 1.264.0, with one named entry in each index space.
        val bytes = (
            "0061736d01000000010e035f017f0060017f0060017f017f0302010204040170000105030100" +
            "010d030100010606017f0041000b090501010001000a09010700027f20000b0b0b0401010161" +
            "0051046e616d650002016d010401000166020601000100016103060100010001620404010001" +
            "5405040100017406040100014d0704010001670804010001650904010001640a060100010001" +
            "780b040100017a"
        ).hexToByteArray()
        val module = Module.decode(bytes)
        val names = assertNotNull(module.nameSection)
        assertEquals("m", names.moduleName)
        assertEquals(mapOf(0 to "f"), names.functionNames)
        assertEquals(mapOf(0 to mapOf(0 to "a")), names.localNames)
        assertEquals(mapOf(0 to mapOf(0 to "b")), names.labelNames)
        assertEquals(mapOf(0 to "T"), names.typeNames)
        assertEquals(mapOf(0 to "t"), names.tableNames)
        assertEquals(mapOf(0 to "M"), names.memoryNames)
        assertEquals(mapOf(0 to "g"), names.globalNames)
        assertEquals(mapOf(0 to "e"), names.elementNames)
        assertEquals(mapOf(0 to "d"), names.dataNames)
        assertEquals(mapOf(0 to mapOf(0 to "x")), names.fieldNames)
        assertEquals(mapOf(0 to "z"), names.tagNames)
        assertFails { (names.fieldNames.getValue(0) as MutableMap).clear() }
        assertFails { (names.tagNames as MutableMap).clear() }
        assertEquals(listOf(Value.I32(42)), Instance(module).invokeFunction(0, listOf(Value.I32(42))))
    }

    @Test
    fun malformedNamesAreIgnoredWithoutChangingModuleSemantics(): Unit = runBlocking {
        val duplicate = byteArrayOf(2, 0) + name("first") + byteArrayOf(0) + name("last")
        val unordered = byteArrayOf(2, 1) + name("first") + byteArrayOf(0) + name("last")
        for (invalid in listOf(
            moduleName + moduleName,
            functions + functions,
            functions + moduleName,
            section(0, name("ok") + byteArrayOf(0)),
            section(3, byteArrayOf(1, 0) + duplicate),
            section(10, byteArrayOf(1, 0) + unordered),
            section(10, byteArrayOf(1, 0, 1, 0, 1, -1)),
            section(11, byteArrayOf(1, 0, 42)),
            section(11, duplicate),
            section(9, unordered),
            section(7, byteArrayOf(0, 0)),
            section(1, duplicate),
            section(1, unordered),
            section(1, byteArrayOf(0, 0)),
            section(2, byteArrayOf(2, 0, 0, 0, 0)),
            section(2, byteArrayOf(2, 1, 0, 0, 0)),
            section(2, byteArrayOf(1, 0) + duplicate),
            section(2, byteArrayOf(1, 0) + unordered),
            functions + section(2, byteArrayOf(0, 1)),
            functions + section(2, byteArrayOf(1, 0, 1, 0, 1, -1)),
            functions + byteArrayOf(2, 2, 0),
        )) {
            val module = trapModule(invalid)
            assertNull(module.nameSection, invalid.contentToString())
            val trap = assertFailsWith<WasmTrap> { Instance(module).invoke("run") }
            assertEquals(TrapKind.UNREACHABLE, trap.kind)
            assertEquals(0, trap.functionIndex)
            assertNull(trap.functionName)
            assertEquals(listOf(0, 1), trap.guestStack.map { it.functionIndex })
        }
    }

    @Test
    fun publishedNamesCannotBeChangedThroughMapViews() {
        val module = trapModule(functions + locals)
        val names: NameSection = assertNotNull(module.nameSection)
        assertFails { (names.functionNames as MutableMap)[0] = "changed" }
        assertFails { (names.localNames as MutableMap).clear() }
        assertFails { (names.localNames.getValue(0) as MutableMap).clear() }
        assertFails { (names.functionNames.keys as MutableSet).remove(0) }
        assertEquals("fail", module.nameSection?.functionNames?.get(0))
    }
}
