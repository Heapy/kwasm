package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.CustomSection
import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.RawImmediate
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.sha256
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ModuleImmutabilityTest {
    @Test
    fun sha256MatchesPublishedTestVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256("abc".encodeToByteArray()).toHexString(),
        )
    }

    @Test
    fun exportNamesAreSharedButResolveToEachInstancesOwnState() {
        val builder = ModuleBuilder().apply {
            globals += Global(GlobalType(ValType.I32, Mutability.VAR), listOf(I32Const(7)))
            exports += Export("counter", ExportDesc.Global(0))
        }
        val module = builder.build(WASM_HEADER).also(ModuleValidator::validate)
        builder.exports.clear()
        val first = Instance(module)
        val second = Instance(module)
        try {
            assertNull(module.export("missing"))
            assertSame(module.exports.single(), module.export("counter"))
            assertSame(module.export("counter"), first.export("counter"))
            assertSame(first.export("counter"), second.export("counter"))
            first.exportedGlobal("counter")!!.set(Value.I32(42))
            assertEquals(Value.I32(42), first.globals.single().value)
            assertEquals(Value.I32(7), second.exportedGlobal("counter")!!.value)
        } finally {
            first.store.cancel()
            second.store.cancel()
        }
    }

    @Test
    fun exportIndexDoesNotHideDuplicateDeclarations() {
        val module = ModuleBuilder().apply {
            globals += Global(GlobalType(ValType.I32, Mutability.CONST), listOf(I32Const(7)))
            val export = Export("repeated", ExportDesc.Global(0))
            exports += export
            exports += export
        }.build(WASM_HEADER)
        val error = assertFailsWith<InvalidModule> { ModuleValidator.validate(module) }
        assertTrue(error.message.orEmpty().contains("duplicate export name 'repeated'"))
    }

    @Test
    fun validatedModuleDeeplyOwnsBodiesTypesAndArrayImmediates(): Unit = runBlocking {
        val parameters = mutableListOf<ValType>()
        val targets = intArrayOf(0)
        val blockBody = mutableListOf<Instr>(I32Const(0), BrTable(targets, 0))
        val functionBody = mutableListOf<Instr>(
            Block(BlockType.Empty, blockBody),
            I32Const(7),
        )
        val builder = ModuleBuilder().apply {
            types += FuncType(parameters, listOf(ValType.I32))
            functions += Function(0, emptyList(), functionBody)
            exports += Export("value", ExportDesc.Function(0))
        }
        val module = builder.build(WASM_HEADER).also(ModuleValidator::validate)

        parameters += ValType.I64
        targets[0] = 99
        blockBody.clear()
        functionBody.clear()
        builder.functions.clear()

        assertEquals(emptyList(), (module.types.single() as FuncType).params)
        assertEquals(listOf(Value.I32(7)), Instance(module).invoke("value"))

        val storedBlock = module.functions.single().body.first() as Block
        val storedTable = storedBlock.body.last() as BrTable
        val exposedTargets = storedTable.targets
        exposedTargets[0] = 77
        assertContentEquals(intArrayOf(0), storedTable.targets)
        assertFails {
            @Suppress("UNCHECKED_CAST")
            (module.functions as MutableList<Function>).clear()
        }
    }

    @Test
    fun rawImmediateArraysAreDefensive() {
        val immediates = longArrayOf(1, 2)
        val bytes = byteArrayOf(3, 4)
        val instruction = RawImmediate(0xFD, immediates, bytes)

        immediates[0] = 9
        bytes[0] = 9
        instruction.immediates[1] = 9
        instruction.bytes[1] = 9

        assertContentEquals(longArrayOf(1, 2), instruction.immediates)
        assertContentEquals(byteArrayOf(3, 4), instruction.bytes)
    }

    @Test
    fun binaryPayloadsAndLazyNamesAreIndependentOfTheBuilderAndInputArrays() {
        val binary = WASM_HEADER.copyOf()
        val payload = byteArrayOf(3, 5, 7)
        val names = byteArrayOf(0, 2, 1, 0x41)
        val offset = mutableListOf<Instr>(I32Const(0))
        val builder = ModuleBuilder().apply {
            dataSegments += DataSegment(DataMode.Active(0, offset), payload)
            dataSegments += DataSegment(DataMode.Passive, payload)
            customSections += CustomSection("name", names)
        }
        val module = builder.build(binary)
        binary.fill(0)
        payload.fill(0)
        names.fill(0)
        offset[0] = I32Const(37)
        builder.dataSegments[0].init.fill(1)
        builder.customSections[0].bytes.fill(1)
        builder.customSections.clear()
        builder.dataSegments.clear()

        assertContentEquals(WASM_HEADER, module.encodedBytes())
        assertContentEquals(Module.decode(WASM_HEADER).encodedSha256(), module.encodedSha256())
        assertEquals("A", module.nameSection?.moduleName)
        assertContentEquals(byteArrayOf(0, 2, 1, 0x41), module.customSections.single().bytes)
        assertEquals(2, module.dataSegments.size)
        val stored = module.dataSegments.first().mode as DataMode.Active
        assertEquals(listOf<Instr>(I32Const(0)), stored.offset)
        assertFails { (stored.offset as MutableList).clear() }
        for (segment in module.dataSegments) {
            segment.init.fill(2)
            assertContentEquals(byteArrayOf(3, 5, 7), segment.init)
        }
    }

    @Test
    fun decodedDataAndCustomSectionsKeepTheirOwnBytesAndStableDigest() {
        val bytes = WASM_HEADER + byteArrayOf(
            0, 6, 1, 0x61, 10, 11, 12, 13,
            11, 7, 1, 1, 4, 20, 21, 22, 23,
        )
        val expected = bytes.copyOf()
        val module = Module.decode(bytes)
        bytes.fill(0)
        module.encodedBytes().fill(0)
        module.customSections.single().bytes.fill(0)
        module.dataSegments.single().init.fill(0)
        assertContentEquals(expected, module.encodedBytes())
        assertContentEquals(Module.decode(expected).encodedSha256(), module.encodedSha256())
        assertContentEquals(byteArrayOf(10, 11, 12, 13), module.customSections.single().bytes)
        assertContentEquals(byteArrayOf(20, 21, 22, 23), module.dataSegments.single().init)
    }

    private companion object {
        val WASM_HEADER: ByteArray =
            byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
    }
}
