package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Handler
import io.heapy.kwasm.fixtures.handlerBytes
import io.heapy.kwasm.fixtures.Optimized
import io.heapy.kwasm.fixtures.Regions
import io.heapy.kwasm.fixtures.regionBytes
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.test.*
import kotlinx.coroutines.*

class LinkedProceduresTest {
    @Test
    fun budgetAndDepthLimitsDispatchBeforeChangingTheGuest() {
        val site = CompilationSite(index("nested"))
        fun link(mode: ProcedureMode, budget: Int) =
            KwasmCompiler(contract, KotlinGenerator(procedures = mode, inlineBudget = budget))
                .compileModule(sites = listOf(site))
        val shared = link(ProcedureMode.Shared, 0).emitted.single()
        val inline = link(ProcedureMode.Inline, 256).emitted.single()
        assertTrue("inline fun" in assertNotNull(inline.procedure).source)
        val helper = assertNotNull(shared.procedure)
        assertFalse("inline fun" in helper.source)
        assertEquals(index("loop"), helper.layout.function)
        assertEquals(shared.source, inline.source)
        val fallback = link(ProcedureMode.InlineOrShared, 0).emitted.single()
        assertEquals(helper.source, fallback.procedure?.source)
        assertNull(link(ProcedureMode.Inline, 0).emitted.single().procedure)
        val compiler = KwasmCompiler(contract, KotlinGenerator(procedures = ProcedureMode.Shared))
        val limited = compiler.compileModule(sites = listOf(site), codeBudgetBytes = shared.source.length)
        assertEquals(mapOf(Refusal.Budget to 1), limited.refusals)
        assertNull(assertIs<Compilation.Emitted<KotlinRegion>>(compiler.compileFunction(index("recur"))).output.procedure)
        val linked = compiler.compileModule(sites = listOf(CompilationSite(index("read")), CompilationSite(index("pair"))))
        val sources = linked.kotlinSources()
        assertEquals(1, sources.values.sumOf { it.lineSequence().count { line -> "internal fun call" in line } })
    }

    @Test
    fun retryOnlyAfterProgressEvenWhenEveryCallMisses(): Unit = runBlocking {
        val code = CompiledModule(Optimized.artifact.id,
            Optimized.artifact.regions.filter { it.layout.function == index("inlineLoop") })
        val reference = instance(settings.copy(listener = StepInterpreter), null)
        val expected = reference.invoke("inlineLoop", i32(37))
        val guest = instance(artifact = code)
        assertEquals(expected, guest.invoke("inlineLoop", i32(37)))
        assertEquals(reference.store.fuel, guest.store.fuel)
        val stats = assertNotNull(guest.store.compiledStats())
        assertEquals(37L, stats.exits)
        assertEquals(1L, stats.completions)
        guest.store.cancel()
        reference.store.cancel()
    }

    @Test
    fun anIsolatedLoopCannotDisplaceItsRegisterSibling(): Unit = runBlocking {
        val module = Module.decode(regionBytes)
        val code = CompiledModule(Regions.artifact.id, Regions.artifact.regions.takeLast(1))
        val store = Store(settings)
        assertTrue(store.installCompiledModule(module, code, code.id.spec))
        store.enableRegionProfiling(module)
        val fast = Instance.instantiate(store, module)
        val slow = Instance.instantiate(Store(settings.copy(listener = StepInterpreter)), module)
        assertEquals(slow.invoke("mix", i32(14)), fast.invoke("mix", i32(14)))
        assertEquals(slow.store.fuel, store.fuel)
        val work = store.regionProfile()!!.regions.filter { it.paid > 0 }
        assertEquals(listOf(2), work.single { it.tier == RegionTier.Register }.region.path)
        assertEquals(listOf(6), work.single { it.tier == RegionTier.Compiled }.region.path)
        store.cancel()
        slow.store.cancel()
    }

    @Test
    fun aLoopInsideTryKeepsTheHandlerWhenItsChildExitsAtThrow(): Unit = runBlocking {
        val module = Module.decode(handlerBytes)
        val slow = Store(settings.copy(listener = StepInterpreter))
        val expected = Instance.instantiate(slow, module).invoke("drive", i32(6))
        assertEquals(i32(6), expected)
        val store = Store(settings)
        store.enableRegionProfiling(module)
        assertTrue(Handler.install(store, module))
        val guest = Instance.instantiate(store, module)
        assertEquals(expected, guest.invoke("drive", i32(6)))
        assertEquals(slow.fuel, store.fuel)
        val stats = assertNotNull(store.compiledStats()?.procedures)
        assertEquals(6L, stats.entries)
        assertEquals(1L, stats.exits)
        val exits = store.regionProfile()!!.regions.single { it.tier == RegionTier.Compiled }.exits
        val point = exits.keys.single()
        assertEquals(0, point.body.function)
        assertEquals(0x08, point.opcode)
        store.cancel()
        slow.cancel()
    }

    @Test
    fun childAdmissionCountsBothFramesAndTheLiveCallerPrefix(): Unit = runBlocking {
        // outer holds 3 while inner computes 100 + (8 + host(x)).
        val fits = ExecutionLimits(maxFrames = 2, maxLocalStackSlots = 2, maxValueStackSlots = 4)
        suspend fun run(limits: ExecutionLimits, code: CompiledModule?): Pair<List<GuestStackFrame>, Long> {
            val config = settings.copy(limits = limits,
                instructionCosts = if (code == null) InstructionCostTable { 1L } else null)
            var calls = 0
            val guest = instance(config, code, imports { calls++; it })
            val store = guest.store
            try {
                if (code != null) store.enableRegionProfiling(contract)
                val frames = if (limits == fits) {
                    assertEquals(i32(119), guest.invoke("outer", i32(4)))
                    emptyList()
                } else {
                    val trap = assertFailsWith<WasmTrap> { guest.invoke("outer", i32(4)) }
                    assertEquals(if (limits.maxValueStackSlots < 4) TrapKind.STACK_EXHAUSTED
                        else TrapKind.CALL_STACK_EXHAUSTED, trap.kind)
                    trap.guestStack
                }
                // Value stack exhaustion occurs after both writes, before entering the host.
                val wrote = limits.maxFrames == 2 && limits.maxLocalStackSlots == 2
                assertEquals(if (wrote) 1 else 0, guest.effects)
                assertEquals(if (wrote) 4 else 0, guest.memory.loadI32(5))
                assertEquals(if (limits == fits) 1 else 0, calls)
                if (code != null) {
                    val stats = assertNotNull(store.compiledStats())
                    assertTrue(stats.entries > 0)
                    assertEquals(if (limits == fits) 1L else 0L, stats.procedures?.entries ?: 0L)
                }
                return frames to store.fuel
            } finally {
                store.cancel()
            }
        }
        for (limits in listOf(fits, fits.copy(maxFrames = 1), fits.copy(maxLocalStackSlots = 1),
            fits.copy(maxValueStackSlots = 3))) {
            val slow = run(limits, null)
            for (code in procedureVariants) assertEquals(slow, run(limits, code), "$limits ${code.id.spec.options}")
        }
    }

    @Test
    fun childExitRestoresTwoFramesWithoutCodeAtEveryPoll(): Unit = runBlocking {
        withTimeout(60_000) {
            val slow = instance(settings.copy(listener = StepInterpreter), null)
            val expected = slow.invoke("nested", i32(11))
            for (code in procedureVariants) for (at in 0 until slow.effects) {
                val guest = instance(artifact = code)
                val store = guest.store
                store.enableRegionProfiling(contract)
                var visited = 0
                lateinit var handle: PauseHandle
                store.observeCompiledCalls { if (visited++ == at) handle = store.requestPause() }
                store.observeCompiledBackedges { if (visited++ == at) handle = store.requestPause() }
                val run = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("nested", i32(11)) }
                store.awaitSnapshotCapturable()
                handle.awaitPaused()
                val live = store.captureSnapshotState(guest)
                assertEquals(at, guest.effects)
                assertEquals(if (at == 0) 1 else 2, live.frames.size)
                if (at > 0) {
                    assertEquals(0, live.frames.last().controls.last().pc)
                    val stats = assertNotNull(store.compiledStats()?.procedures)
                    assertEquals(1L, stats.entries)
                    assertEquals(1L, stats.exits)
                    assertTrue(stats.paid > 0)
                }
                val bytes = KwasmSnapshot.capture(guest)
                handle.resume()
                assertEquals(expected, run.await())
                val cold = KwasmSnapshot.restore(bytes, contract, Store(settings), imports())
                assertEquals(expected, cold.resume())
                for (other in listOf(guest, cold)) {
                    assertEquals(slow.effects, other.effects)
                    assertEquals(slow.store.fuel, other.store.fuel)
                    assertContentEquals(slow.memory.borrowBytes(), other.memory.borrowBytes())
                    other.store.cancel()
                }

                val cancelled = instance(artifact = code)
                var polls = 0
                cancelled.store.observeCompiledCalls { if (polls++ == at) cancelled.store.cancel() }
                cancelled.store.observeCompiledBackedges { if (polls++ == at) cancelled.store.cancel() }
                assertFailsWith<CancellationException> { cancelled.invoke("nested", i32(11)) }
                assertEquals(at, cancelled.effects)
                assertEquals(at + 1, polls)
            }
            slow.store.cancel()
        }
    }
}
