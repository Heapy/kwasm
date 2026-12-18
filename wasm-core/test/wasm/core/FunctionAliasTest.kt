package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Table
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class FunctionAliasTest {
    private val signature = FuncType(emptyList(), listOf(ValType.I32))
    private fun module(build: ModuleBuilder.() -> Unit): Module = ModuleBuilder().apply {
        types += signature
        build()
    }.build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)).also(ModuleValidator::validate)

    private fun caller() = module {
        imports += Import("m", "f", ImportDesc.Function(0))
        functions += Function(0, emptyList(), listOf(Instr.Call(0)))
        exports += Export("run", ExportDesc.Function(1))
        exports += Export("f", ExportDesc.Function(0))
    }

    private fun target() = module {
        types += FuncType(emptyList(), emptyList())
        functions += Function(0, emptyList(), listOf(Instr.I32Const(42)))
        functions += Function(1, emptyList(), emptyList())
        exports += Export("f", ExportDesc.Function(0))
    }

    @Test
    fun modifyingAHostListCannotReplaceAValidatedImport(): Unit = runBlocking {
        val bindings = mutableListOf(HostImport(signature) { listOf(Value.I32(42)) })
        val imports = ResolvedImports(functions = bindings)
        val instance = Instance(caller(), imports)
        bindings[0] = HostImport(signature) { listOf(Value.I32(99)) }
        assertEquals(listOf(Value.I32(42)), instance.invoke("run"))
        bindings.clear()
        assertEquals(listOf(Value.I32(42)), instance.invoke("f"))
    }

    @Test
    fun hostSignatureIsFrozenWithItsBinding(): Unit = runBlocking {
        val params = mutableListOf<ValType>()
        val results = mutableListOf<ValType>(ValType.I32)
        val host = HostImport(FuncType(params, results)) { listOf(Value.I32(42)) }
        val instance = Instance(caller(), ResolvedImports(functions = listOf(host)))
        params += ValType.F64
        results.clear()
        assertEquals(signature, host.type)
        assertEquals(listOf(Value.I32(42)), instance.invoke("run"))
    }

    @Test
    fun linkerPreservesHostCallsAcrossStoresAndGuestReexports(): Unit = runBlocking {
        val source = Instance(target())
        val linker = Linker().defineInstance("m", source)
        val other = linker.instantiate(caller())
        assertEquals(listOf(Value.I32(42)), other.invoke("run"))
        val alias = Linker().defineInstance("m", other).instantiate(caller(), other.store)
        val reexport = Linker().defineInstance("m", alias).instantiate(caller(), other.store)
        assertEquals(listOf(Value.I32(42)), reexport.invoke("run"))
        assertEquals(listOf(Value.I32(42)), reexport.invoke("f"))
        assertTrue(source.store.stack.frames.isEmpty())
        assertTrue(other.store.stack.frames.isEmpty())
    }

    @Test
    fun namespaceReplacementRemovesOldNamesOnlyForFutureLinks(): Unit = runBlocking {
        val store = Store()
        try {
            val first = Instance(store, target(), ResolvedImports())
            val next = Instance(store, module {
                functions += Function(0, emptyList(), listOf(Instr.I32Const(8)))
                exports += Export("f", ExportDesc.Function(0))
            }, ResolvedImports())
            val linker = Linker().defineInstance("m", first)
                .defineFunction("m", "stale", signature) { listOf(Value.I32(-1)) }
            val old = linker.instantiate(caller(), store)
            assertFailsWith<LinkException> { linker.defineInstance("m", next) }
            assertTrue(linker.isDefined("m", "stale"))
            linker.defineInstance("m", next, replaceNamespace = true)
            assertTrue(!linker.isDefined("m", "stale"))
            assertEquals(listOf(Value.I32(42)), old.invoke("run"))
            assertEquals(listOf(Value.I32(8)), linker.instantiate(caller(), store).invoke("run"))
        } finally {
            store.cancel()
        }
    }

    @Test
    fun callerAwareReexportsUseTheOriginalImportOwnerOnBothLinkPaths(): Unit = runBlocking {
        val owners = mutableListOf<Instance>()
        val host = HostImport(signature, CallerAwareHostFunction { context, _ ->
            owners += context.caller
            assertEquals(0, context.functionIndex)
            listOf(Value.I32(7))
        })
        val provider = Instance(caller(), ResolvedImports(functions = listOf(host)))
        val alias = Linker().defineInstance("m", provider).instantiate(caller(), provider.store)
        val remote = Linker().defineInstance("m", alias).instantiate(caller())
        try {
            assertTrue(alias.imports.functions.single() is GuestFunctionAddress)
            assertTrue(remote.imports.functions.single() is HostImport)
            assertEquals(listOf(Value.I32(7)), alias.invoke("run"))
            assertEquals(listOf(Value.I32(7)), remote.invoke("run"))
            assertEquals(listOf(provider, provider), owners)
        } finally {
            remote.store.cancel()
            provider.store.cancel()
        }
    }

    @Test
    fun eachAliasMustNameACompatibleFunctionInTheSameStore() {
        val base = Instance(target())
        val consumer = caller()
        fun alias(index: Int, store: Store = base.store): Instance {
            val imported = base.functionAddress(index)
            return Instance(store, consumer, ResolvedImports(functions = listOf(imported)))
        }
        alias(0)
        assertFailsWith<LinkException> { alias(1) }
        assertFailsWith<LinkException> { alias(-1) }
        assertFailsWith<LinkException> { alias(base.functionCount) }
        assertFailsWith<LinkException> { alias(0, Store()) }
    }

    @Test
    fun foreignAndUnboundTableEntriesNeverRunUnderTheWrongStore(): Unit = runBlocking {
        val caller = Instance(module {
            tables += Table(TableType(FuncRefType, Limits(1u, 1u)))
            functions += Function(0, emptyList(), listOf(Instr.I32Const(0), Instr.CallIndirect(0, 0)))
            exports += Export("run", ExportDesc.Function(0))
        })
        val foreign = Instance(target())
        val table = caller.tables.single()
        table.set(0, Value.Ref.Func(0, foreign))
        assertFailsWith<LinkException> { caller.invoke("run") }
        assertTrue(foreign.store.stack.frames.isEmpty())
        assertEquals(listOf(Value.I32(42)), foreign.invoke("f"))
        table.set(0, Value.Ref.Func(Int.MAX_VALUE))
        assertFailsWith<LinkException> { caller.invoke("run") }
        val local = Instance(caller.store, target(), ResolvedImports())
        table.set(0, Value.Ref.Func(0, local))
        assertEquals(listOf(Value.I32(42)), caller.invoke("run"))
    }
}
