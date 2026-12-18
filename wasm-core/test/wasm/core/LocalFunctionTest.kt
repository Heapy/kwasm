package io.heapy.kwasm

import io.heapy.kwasm.binary.CustomSection
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class LocalFunctionTest {
    @Test
    fun localSignaturesShareModuleTypesAndSkipImports() {
        val importedType = FuncType(emptyList(), emptyList())
        val localType = FuncType(listOf(ValType.I32), listOf(ValType.I32))
        val module = directCallModule(importedType, localType)
        val instance = Instance(
            Store(),
            module,
            ResolvedImports(
                functions = listOf(HostImport(importedType) { emptyList() }),
            ),
        )

        assertSame(module.localFunctions, module.functions)
        for (index in 0..1) {
            assertSame(module.types[1], module.localFunctions.type(index))
            assertSame(instance.functionType(index + 1), module.localFunctions.type(index))
        }
        assertSame(instance.imports.functions.single().type, instance.functionType(0))
        assertEquals(listOf("entry", "add"), (1..2).map { module.nameSection?.functionNames?.get(it) })
    }

    @Test
    fun directLocalCallPreservesListenerArguments(): Unit = runBlocking {
        val importedType = FuncType(emptyList(), emptyList())
        val localType = FuncType(listOf(ValType.I32), listOf(ValType.I32))
        val calls = mutableListOf<Pair<Int, List<Value>>>()
        val store = Store(
            StoreConfig(
                listener = object : ExecutionListener {
                    override fun onCallStarted(
                        instance: Instance,
                        functionIndex: Int,
                        arguments: List<Value>,
                    ) {
                        val name = if (functionIndex == 1) "entry" else "add"
                        assertEquals(name, instance.store.stack.frames.last().functionName)
                        calls += functionIndex to arguments
                    }
                },
            ),
        )
        val instance = Instance(
            store,
            directCallModule(importedType, localType),
            ResolvedImports(
                functions = listOf(
                    HostImport(importedType) {
                        error("unused imported function must stay on the fallback path")
                    },
                ),
            ),
        )

        assertEquals(
            listOf(Value.I32(42)),
            instance.invoke("entry", listOf(Value.I32(41))),
        )
        assertEquals(
            listOf(
                1 to listOf<Value>(Value.I32(41)),
                2 to listOf<Value>(Value.I32(41)),
            ),
            calls,
        )
    }

    private fun directCallModule(importedType: FuncType, localType: FuncType): Module =
        ModuleBuilder().apply {
            types += importedType
            types += localType
            imports += Import("host", "unused", ImportDesc.Function(0))
            functions += Function(
                typeIndex = 1,
                locals = emptyList(),
                body = listOf(LocalGet(0), Call(2)),
            )
            functions += Function(
                typeIndex = 1,
                locals = listOf(ValType.I64),
                body = listOf(LocalGet(0), I32Const(1), Numeric(0x6A)),
            )
            exports += Export("entry", ExportDesc.Function(1))
            customSections += CustomSection(
                "name",
                byteArrayOf(
                    0x01,
                    0x0D,
                    0x02,
                    0x01,
                    0x05,
                    0x65,
                    0x6E,
                    0x74,
                    0x72,
                    0x79,
                    0x02,
                    0x03,
                    0x61,
                    0x64,
                    0x64,
                ),
            )
        }.build(WASM_HEADER).also(ModuleValidator::validate)

    private companion object {
        val WASM_HEADER: ByteArray =
            byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
    }
}
