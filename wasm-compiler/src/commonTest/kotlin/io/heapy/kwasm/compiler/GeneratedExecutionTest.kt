package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.fixtures.*
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

internal val settings = StoreConfig(fuelEnabled = true, initialFuel = 10_000, canonicalizeNaNs = true)
internal expect fun platformVariants(module: Module): List<CompiledModule>
internal val procedureVariants = listOf(ProcedureInline.artifact, ProcedureShared.artifact)
internal val variants = listOf(
    Optimized.artifact, Promoted.artifact, Baseline.artifact, NoInvariants.artifact, NoInduction.artifact, NoRanges.artifact,
    Interprocedural.artifact,
) + platformVariants(contract)
internal fun i32(vararg values: Int): List<Value> = values.map { Value.I32(it) }
internal fun imports(host: HostFunction = HostFunction { it }) =
    ResolvedImports(functions = listOf(HostImport(contract.functionType(0), host)))
internal fun instance(
    config: StoreConfig = settings,
    artifact: CompiledModule? = Optimized.artifact,
    bindings: ResolvedImports = imports(),
): Instance {
    val store = Store(config)
    if (artifact != null) check(store.installCompiledModule(contract, artifact, artifact.id.spec))
    return Instance.instantiate(store, contract, bindings)
}
internal val Instance.memory get() = exportedMemory("mem")!!
internal val Instance.effects get() = (exportedGlobal("effects")!!.value as Value.I32).v

class GeneratedExecutionTest {
    @Test
    fun bytePageGrowthRetainsTheLogicalEndAcrossCompiledInvocations(): Unit = runBlocking {
        val module = Module.decode(growingBytes, features = ModuleFeatures(customPageSizes = true))
        suspend fun run(config: StoreConfig, code: CompiledModule?): Pair<List<GuestStackFrame>, Long> {
            val store = Store(config)
            try {
                if (code != null) assertTrue(store.installCompiledModule(module, code, code.id.spec))
                val instance = Instance.instantiate(store, module)
                val memory = instance.memories.single()
                // The first grow reserves ten bytes. The second grows within that allocation.
                for (n in 7L..8L) {
                    assertEquals(n, memory.grow(1))
                    assertEquals(i32(0x44332211), instance.invoke("exchange", i32(n.toInt() - 3, 0x44332211)))
                }
                val bytes = memory.load(0, 9)
                val trap = assertFailsWith<WasmTrap> { instance.invoke("exchange", i32(6, -1)) }
                assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
                assertContentEquals(bytes, memory.load(0, 9))
                if (code != null) {
                    val counts = assertNotNull(store.compiledStats())
                    assertEquals(2L, counts.completions)
                    assertEquals(1L, counts.exits)
                }
                return trap.guestStack to store.fuel
            } finally {
                store.cancel()
            }
        }
        val reference = run(settings.copy(listener = StepInterpreter), null)
        assertEquals(reference, run(settings, null))
        for (code in listOf(Growing.artifact) + platformVariants(module)) {
            assertEquals(reference, run(settings, code))
        }
    }

    private data class Outcome(
        val result: List<Value>?, val trap: TrapKind?, val frames: List<GuestStackFrame>, val effects: Int,
        val bytes: Int, val fuel: Long,
    )

    private suspend fun execute(name: String, args: List<Value>, artifact: CompiledModule?, config: StoreConfig): Outcome {
        val guest = instance(config, artifact)
        return try {
            guest.memory.store(0, ByteArray(37) { (it + 1).toByte() })
            var trap: WasmTrap? = null
            val result = try { guest.invoke(name, args) } catch (failure: WasmTrap) { trap = failure; null }
            val stats = guest.store.compiledStats()
            if (artifact != null && config == settings) assertTrue(assertNotNull(stats).entries > 0, name)
            if (config.listener != null || config.instructionCosts != null) assertEquals(0L, stats?.entries ?: 0L)
            Outcome(result, trap?.kind, trap?.guestStack.orEmpty(), guest.effects,
                guest.memory.borrowBytes().contentHashCode(), guest.store.fuel)
        } finally {
            guest.store.cancel()
        }
    }

    private suspend fun compare(name: String, args: List<Value>, config: StoreConfig = settings) {
        val slow = execute(name, args, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
        val linked = procedureVariants.filter { it.regions.any { region -> region.layout.function == index(name) } }
        for (variant in variants + linked) {
            assertEquals(slow, execute(name, args, variant, config), "$name $args ${variant.id.spec.options} fuel=${config.initialFuel}")
        }
    }

    @Test
    fun overlapUnalignedWrapAndFirstOrLastFaults(): Unit = runBlocking {
        for ((start, limit) in listOf(
            0 to 1, 1 to 7, 2 to 9, 65530 to 65531, 65531 to 65532, 65529 to 65535, -1 to 1,
        )) compare("loop", i32(start, limit, -5))
        compare("nested", i32(9))
        compare("fold", emptyList())
        for (addr in listOf(0, 7, 65532, 65533, 65534, 65535, -1)) {
            compare("read", i32(addr))
            compare("pair", i32(addr))
        }
        compare("direct", i32(-7))
        compare("indirect", i32(9))
        compare("inlineLoop", i32(9))
        for (limits in listOf(ExecutionLimits(maxFrames = 1), ExecutionLimits(maxValueStackSlots = 1),
            ExecutionLimits(maxLocalStackSlots = 1))) {
            compare("direct", i32(2), settings.copy(limits = limits))
        }
        compare("nested", i32(65535), settings.copy(initialFuel = 63))
        for (value in listOf(0, 1, -1, 17)) {
            compare("arms", i32(value))
            compare("choose", i32(value))
            compare("drop", i32(value))
            compare("div", i32(Int.MIN_VALUE, value))
            compare("wide", listOf(Value.I64(Long.MIN_VALUE), Value.I64(value.toLong())))
        }
        compare("recur", i32(100))
        compare("recur", i32(20), settings.copy(limits = ExecutionLimits(maxFrames = 5)))
        compare("nested", i32(7), settings.copy(limits = ExecutionLimits(maxValueStackSlots = 3)))
    }

    @Test
    fun everyFuelPrefixAndShortCountdownMatchesSource(): Unit = runBlocking {
        for (fuel in 0L..86L) compare("nested", i32(7), settings.copy(initialFuel = fuel))
        for (fuel in 0L..66L) {
            compare("inlineLoop", i32(4), settings.copy(initialFuel = fuel))
            compare("pair", i32(65532), settings.copy(initialFuel = fuel))
        }
        for (interval in listOf(1, 3, 21, 22, 23, 24, 43, 64)) {
            compare("nested", i32(13), settings.copy(checkpointInterval = interval))
        }
        val costs = settings.copy(instructionCosts = InstructionCostTable { 1L })
        val reference = execute("loop", i32(3, 15, 5), null, costs)
        assertEquals(reference, execute("loop", i32(3, 15, 5), Optimized.artifact, costs))
        assertEquals(reference, execute("loop", i32(3, 15, 5), Optimized.artifact,
            settings.copy(listener = object : ExecutionListener {})))
    }

    @Test
    fun callsDispatchThroughCurrentStoreAndReenterAtTheContinuation(): Unit = runBlocking {
        val guest = instance()
        assertEquals(i32(26), guest.invoke("mixed", i32(7)))
        val stats = assertNotNull(guest.store.compiledStats())
        assertEquals(3L, stats.entries) // caller, leaf called by the VM bridge, caller continuation
        assertEquals(1L, stats.exits)
        assertEquals(2L, stats.completions)
        assertEquals(i32(22), guest.invoke("direct", i32(7)))
        assertEquals(i32(22), guest.invoke("indirect", i32(7)))
        guest.exportedTable("targets")!!.set(0, Value.Ref.Func(index("direct"), guest))
        assertEquals(i32(23), guest.invoke("indirect", i32(7)))
        assertEquals(9L, guest.store.compiledStats()!!.completions)
        guest.store.cancel()
    }

    @Test
    fun eachImportObservesTheCurrentInstanceAndCanReplaceItsMemory(): Unit = runBlocking {
        for (answer in listOf(7, 42)) {
            lateinit var guest: Instance
            guest = instance(bindings = imports { args ->
                assertEquals(i32(15), args)
                assertEquals(1L, guest.memory.grow(1))
                guest.memory.storeI32(5, answer)
                i32(answer)
            })
            assertEquals(i32(111 + 2 * answer), guest.invoke("outer", i32(15)))
            assertEquals(1, guest.effects)
            assertEquals(2L, guest.store.compiledStats()!!.exits)
            assertEquals(i32(1), guest.invoke("paged", i32(65536)))
            val count = guest.store.compiledStats()!!.entries
            assertEquals(2L, guest.memory.grow(4096))
            assertEquals(i32(2), guest.invoke("paged", i32(65536)))
            assertEquals(count, guest.store.compiledStats()!!.entries)
            assertTrue(guest.store.compiledStats()!!.refused > 0)
            guest.store.cancel()
        }
    }

    @Test
    fun devReloadOrDifferentPolicyFallsBackToTheActualGuest(): Unit = runBlocking {
        val store = Store(settings)
        val changed = Module.decode(io.heapy.kwasm.wat.WatComposer.compose(
            """(module (func (export "leaf") (param i32) (result i32) i32.const 123))""",
        ))
        assertTrue(Optimized.install(store, contract))
        assertFalse(Optimized.install(store, changed))
        assertEquals(i32(123), Instance.instantiate(store, changed).invoke("leaf", i32(7)))
        assertFalse(Optimized.install(store, contract, Baseline.spec))
        assertEquals(i32(21), Instance.instantiate(store, contract, imports()).invoke("leaf", i32(7)))
        assertEquals(0L, store.compiledStats()!!.entries)
        assertFalse(Optimized.install(Store(), contract))
        store.cancel()
    }
}
