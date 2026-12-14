package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr.FcIndex
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class GlobalInstanceTest {
    @Test
    fun defaultValuesMatchTheDeclaredRepresentation(): Unit = runBlocking {
        for ((type, zero) in listOf(
            ValType.I32 to Value.I32(0),
            ValType.I64 to Value.I64(0),
            ValType.F32 to Value.F32(0f),
            ValType.F64 to Value.F64(0.0),
            ValType.V128 to Value.V128(ByteArray(16)),
            FuncRefType to Value.NULL_FUNC,
            ValType.Ref.ExternRef to Value.NULL_EXTERN,
            RefType(HeapType.Exn, true) to Value.NULL_EXN,
            RefType(HeapType.Struct, true) to Value.NULL_GC,
        )) {
            assertEquals(zero, GlobalInstance(GlobalType(type, Mutability.VAR)).value)
        }
        val type = GlobalType(ValType.I64, Mutability.CONST)
        val global = GlobalInstance(type)
        val instance = Linker().defineGlobal("m", "g", global).instantiate(readModule(type))
        assertEquals(listOf(Value.I64(0)), instance.invoke("read"))
        assertFailsWith<IllegalArgumentException> { global.init(Value.I64(12)) }
    }

    @Test
    fun rejectedAssignmentsDoNotChangeTheExistingValue() {
        val global = GlobalInstance(GlobalType(ValType.F64, Mutability.VAR))
        global.init(Value.F64(-1.5))
        assertFailsWith<IllegalArgumentException> { global.set(Value.I64(7)) }
        assertFailsWith<IllegalArgumentException> { global.init(Value.I32(4)) }
        assertEquals(Value.F64(-1.5), global.value)
        global.set(Value.F64(2.5))
        assertEquals(Value.F64(2.5), global.value)

        val vector = GlobalInstance(GlobalType(ValType.V128, Mutability.VAR))
        assertFailsWith<IllegalArgumentException> { vector.set(Value.V128(ByteArray(15))) }
        assertEquals(Value.V128(ByteArray(16)), vector.value)

        val constant = GlobalInstance(GlobalType(ValType.I32, Mutability.CONST))
        assertFailsWith<IllegalArgumentException> { constant.init(Value.I64(0)) }
        constant.init(Value.I32(7))
        assertFailsWith<IllegalArgumentException> { constant.init(Value.I32(8)) }
        assertFailsWith<IllegalArgumentException> { constant.set(Value.I32(9)) }
        assertEquals(Value.I32(7), constant.value)
    }

    @Test
    fun nonNullableGlobalsMustBeReadyBeforeEitherImportPath(): Unit = runBlocking {
        val type = GlobalType(RefType(HeapType.I31, false), Mutability.VAR)
        val global = GlobalInstance(type)
        val module = readModule(type)
        val linker = Linker().defineGlobal("m", "g", global)
        val imports = ResolvedImports(globals = listOf(global))
        assertFailsWith<IllegalStateException> { global.value }
        val failures = listOf(
            assertFailsWith<LinkException> { linker.instantiate(module) },
            assertFailsWith<LinkException> { Instance(module, imports) },
        )
        for (failure in failures) {
            assertEquals("m", failure.importModule)
            assertEquals("g", failure.importName)
            assertTrue("uninitialized global" in failure.message.orEmpty())
        }
        assertFailsWith<IllegalArgumentException> { global.init(Value.NULL_GC) }
        global.init(Value.Ref.I31(7))
        val one = linker.instantiate(module)
        val two = Instance(module, imports)
        assertSame(global, one.globals.single())
        assertEquals(listOf(Value.Ref.I31(7)), one.invoke("read"))
        assertFailsWith<IllegalArgumentException> { global.set(Value.Ref.Extern(8)) }
        assertEquals(listOf(Value.Ref.I31(7)), two.invoke("read"))
        global.set(Value.Ref.I31(9))
        assertEquals(listOf(Value.Ref.I31(9)), one.invoke("read"))
    }

    @Test
    fun failedLinkDoesNotSealAnImmutableDefault() {
        val type = GlobalType(ValType.I32, Mutability.CONST)
        val global = GlobalInstance(type)
        val consumer = module {
            imports += Import("m", "g", ImportDesc.Global(type))
            imports += Import("m", "other", ImportDesc.Global(type))
        }
        val wrongType = GlobalInstance(GlobalType(ValType.I32, Mutability.VAR))
        val failure = assertFailsWith<LinkException> {
            Instance(consumer, ResolvedImports(globals = listOf(global, wrongType)))
        }
        assertEquals("other", failure.importName)
        global.init(Value.I32(11))
        assertEquals(Value.I32(11), global.value)
    }

    @Test
    fun indexedValuesAreCheckedInTheirDefiningModuleDuringRestore() {
        val context = module { types += FuncType(emptyList(), emptyList()) }
        val actual = GlobalType(RefType(HeapType.Index(0), true), Mutability.CONST)
        val global = GlobalInstance(actual, context).apply { init(Value.NULL_FUNC) }
        val consumer = module {
            types += StructType(emptyList())
            imports += Import("m", "g", ImportDesc.Global(GlobalType(FuncRefType, Mutability.CONST)))
        }
        val instance = Linker().defineGlobal("m", "g", global).instantiate(consumer)
        val snapshot = instance.captureRuntimeSnapshot(copyMemories = true)
        instance.validateRuntimeSnapshot(snapshot)
        instance.restoreRuntimeSnapshot(snapshot, freshInstance = false)
        assertEquals(Value.NULL_FUNC, global.value)
        assertFailsWith<IllegalArgumentException> { global.init(Value.NULL_FUNC) }
        assertFailsWith<IllegalArgumentException> { GlobalInstance(actual) }
    }

    private fun readModule(type: GlobalType): Module = module {
        imports += Import("m", "g", ImportDesc.Global(type))
        types += FuncType(emptyList(), listOf(type.type))
        functions += Function(0, emptyList(), listOf(FcIndex(0x23, 0)))
        exports += Export("read", ExportDesc.Function(0))
    }

    private fun module(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure)
            .build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
            .also(ModuleValidator::validate)
}
