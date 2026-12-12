package io.heapy.kwasm.bindgen

import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.I64
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class WasmGeneratedBinaryContractTest {
    @Test
    fun linkedKotlinWasmGuestsHaveTypedImportsExportsAndAccessibleMemory() {
        val binaries = checkNotNull(
            System.getProperty("kwasm.bindgen.contract.binaries"),
        ) {
            "kwasm.bindgen.contract.binaries was not configured"
        }.split(File.pathSeparator)
        assertEquals(2, binaries.size, "expected wasmJs and wasmWasi linked modules")
        val (js, wasi) = binaries.map {
            Module.decode(File(it).readBytes(), ModuleValidationLimits(allowInertV128Types = true))
        }

        // Kotlin 2.5's JS loader supplies the memory. The identically named
        // externref global in that binary cannot stand in for the memory import.
        val memory = js.imports.single { it.desc is ImportDesc.Memory }
        assertEquals("intrinsics", memory.module)
        assertEquals("memory", memory.field)
        assertEquals(IndexType.I32, assertIs<ImportDesc.Memory>(memory.desc).type.limits.indexType)
        assertEquals(0, js.memories.size)

        assertEquals(0, wasi.importedMemoryCount)
        assertEquals(IndexType.I32, wasi.memories.single().type.limits.indexType)
        assertEquals(ExportDesc.Memory(0), wasi.exports.single { it.name == WasmGuestRuntimeAbi.MEMORY_EXPORT }.desc)

        for (module in listOf(js, wasi)) {
            val imports = module.imports.filter { it.module == WasmGuestRuntimeAbi.HOST_IMPORT_MODULE }
            fun importType(name: String): FuncType {
                val function = assertIs<ImportDesc.Function>(imports.single { it.field == name }.desc)
                return module.functionTypeByTypeIndex(function.typeIndex)
            }
            fun exportType(name: String): FuncType {
                val function = assertIs<ExportDesc.Function>(module.exports.single { it.name == name }.desc)
                return module.functionType(function.index)
            }

            val twoIntsToLong = FuncType(listOf(I32, I32), listOf(I64))
            assertEquals(twoIntsToLong, importType(WasmGuestRuntimeAbi.HOST_BEGIN_IMPORT))
            assertEquals(
                FuncType(listOf(I32, I32, I32), listOf(I32)),
                importType(WasmGuestRuntimeAbi.HOST_FINISH_IMPORT),
            )
            assertEquals(FuncType(listOf(I32), listOf(I32)), exportType(WasmGuestRuntimeAbi.ALLOCATE_EXPORT))
            assertEquals(FuncType(listOf(I32, I32), emptyList()), exportType(WasmGuestRuntimeAbi.FREE_EXPORT))
            assertEquals(twoIntsToLong, exportType(WasmGuestRuntimeAbi.INVOKE_EXPORT))
        }
    }
}
