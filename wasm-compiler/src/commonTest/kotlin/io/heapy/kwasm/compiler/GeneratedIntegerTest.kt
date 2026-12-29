package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.fixtures.Aliases
import io.heapy.kwasm.fixtures.Integers
import io.heapy.kwasm.fixtures.aliasBytes
import io.heapy.kwasm.fixtures.integerBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class GeneratedIntegerTest {
    @Test
    fun allGeneratedIntegerOperatorsAgreeWithStepping(): Unit = runBlocking {
        val module = Module.decode(integerBytes)
        checkOperators(module, Integers.artifact)
        for (variant in platformVariants(module)) checkOperators(module, variant)
    }

    @Test
    fun aliasedGlobalsDisableIndependentPromotionBeforeTheFirstWrite(): Unit = runBlocking {
        val module = Module.decode(aliasBytes)
        for (alias in listOf(true, false)) {
            val store = Store(settings)
            val a = GlobalInstance(GlobalType(ValType.I32, Mutability.VAR))
            val b = if (alias) a else GlobalInstance(a.type)
            b.set(Value.I32(2))
            assertTrue(Aliases.install(store, module))
            val guest = Instance.instantiate(store, module, ResolvedImports(globals = listOf(a, b)))
            assertEquals(i32(if (alias) 14 else 8), guest.invoke("test", i32(2)))
            assertEquals(if (alias) 0L else 1L, store.compiledStats()!!.entries)
            assertEquals(Value.I32(if (alias) 14 else 2), a.value)
            store.cancel()
        }
    }
}

internal suspend fun checkOperators(module: Module, artifact: CompiledModule) {
    val config = settings.copy(initialFuel = 1_000_000L)
    val slow = Instance.instantiate(Store(config.copy(instructionCosts = InstructionCostTable { 1L })), module)
    val fast = Instance.instantiate(Store(config), module)
    assertTrue(fast.store.installCompiledModule(module, artifact, artifact.id.spec))
    val values = listOf(0L, 1L, 31L, 64L, -1L, Int.MIN_VALUE.toLong(), Long.MIN_VALUE, Long.MAX_VALUE, -0x700010009L)
    var calls = 0L
    for (export in module.exports) {
        val type = module.functionType((export.desc as ExportDesc.Function).index)
        fun arg(value: Long) = if (type.params.first() == ValType.I32) Value.I32(value.toInt()) else Value.I64(value)
        for (a in values) for (b in if (type.params.size > 1) values else listOf(0L)) {
            val args = if (type.params.size > 1) listOf(arg(a), arg(b)) else listOf(arg(a))
            suspend fun Instance.run() = try {
                invoke(export.name, args).single() to null
            } catch (trap: WasmTrap) {
                null to (trap.kind to trap.guestStack)
            }
            assertEquals(slow.run(), fast.run(), "${export.name} $args")
            assertEquals(slow.store.fuel, fast.store.fuel)
            calls++
        }
    }
    assertEquals(calls, fast.store.compiledStats()!!.entries)
    fast.store.cancel()
    slow.store.cancel()
}
