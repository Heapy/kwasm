package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Regions
import io.heapy.kwasm.fixtures.regionBytes
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class RegionProfileTest {
    private fun guest(text: String) = Module.decode(WatComposer.compose(text))

    @Test
    fun firstCommittedPcAndRequestedRootAreDifferentCoordinates() {
        val module = guest("""
            (module (memory 1)
              (func (param i32)
                local.get 0 if
                  loop block i32.const 0 memory.grow drop end end
                else
                  loop block nop memory.size drop end end
                end)
              (func (result i32) i32.const 0)
              (func))
        """)
        val issues = mutableListOf<CompilationIssue>()
        val compiler = KwasmCompiler(module, KotlinGenerator()) { issues += it }
        for (arm in listOf(1, 1.inv())) {
            val path = listOf(arm, 0)
            assertIs<Compilation.Declined>(compiler.compileRegion(0, path))
            val issue = issues.last()
            assertEquals(compiler.id.moduleSha256, issue.moduleSha256)
            assertEquals(CompilationSite(0, path), issue.site)
            assertEquals(CompilationStage.Lowering, issue.stage)
            assertEquals(path + 0, issue.at.path)
            assertEquals(1, issue.at.pc)
            assertEquals(if (arm == 1) 0x40 else 0x3f, issue.at.opcode)
        }
        compiler.compileModule(codeBudgetBytes = 0, sites = listOf(CompilationSite(1)))
        assertEquals(CompilationStage.Compiler, issues.last().stage)
        assertEquals(Refusal.Budget, issues.last().reason)
        assertIs<Compilation.Declined>(compiler.compileFunction(2))
        assertEquals(CompilationStage.Generator, issues.last().stage)
        assertEquals(4, issues.size)
    }

    private val twoLoops = """
        (module
          (func (param i32) (result i32) local.get 0 i32.const 1 i32.sub)
          (func (export "test") (param i32 i32)
            local.get 0 if
              loop local.get 1 call 0 local.tee 1 br_if 0 end
            else
              loop local.get 1 call 0 local.tee 1 br_if 0 end
            end))
    """

    @Test
    fun nestedCostsAreExclusiveEvenWhenSitesOverflow(): Unit = runBlocking {
        val module = guest(twoLoops)
        for (capacity in listOf(1, 16)) {
            val store = Store(settings.copy(instructionCosts = InstructionCostTable { 1 }))
            try {
                store.enableRegionProfiling(module, maxSites = capacity)
                val sampler = store.enableRegionSampling(module)
                val instance = Instance.instantiate(store, module)
                sampler.request()
                instance.invoke("test", i32(1, 3))
                instance.invoke("test", i32(0, 5))
                val profile = assertNotNull(store.regionProfile())
                assertEquals(2 * 3L + 8 * 7L, settings.initialFuel - store.fuel)
                assertEquals(settings.initialFuel - store.fuel, profile.regions.sumOf { it.paid } + profile.overflowPaid)
                assertEquals(module.encodedSha256().toHexString(), profile.moduleSha256)
                assertEquals(1, store.regionSamples()!!.self[RegionId(1, emptyList())]?.toInt())
                if (capacity == 1) {
                    assertEquals(1, profile.regions.size)
                    assertTrue(profile.overflowEvents > 0 && profile.overflowPaid > 0)
                    assertFailsWith<IllegalArgumentException> { CompilationProfile.fromRegions(profile) }
                } else {
                    assertEquals(0, profile.overflowEvents)
                    assertEquals(4, profile.regions.size)
                    assertEquals(2, profile.calls.size)
                    for ((arm, count) in listOf(1 to 3L, 1.inv() to 5L)) {
                        val id = RegionId(1, listOf(arm, 0))
                        val loop = profile.regions.single { it.region == id }
                        assertEquals(count, loop.entries)
                        assertEquals(count, loop.completed)
                        assertEquals(count * 4, loop.paid)
                        val call = profile.calls.single { it.point.body == id }
                        assertEquals(RegionPoint(id, 1, 0x10), call.point)
                        assertEquals(mapOf(ObservedTarget(0, true) to count), call.targets)
                    }
                }
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun distinctArmsOrderByMeasuredEntriesWithoutHeatingTheirSibling(): Unit = runBlocking {
        val module = guest(twoLoops)
        val store = Store(settings.copy(listener = StepInterpreter))
        try {
            store.enableRegionProfiling(module)
            val instance = Instance.instantiate(store, module)
            instance.invoke("test", i32(0, 5))
            val first = CompilationSite(1, listOf(1, 0))
            val second = CompilationSite(1, listOf(1.inv(), 0))
            val sites = listOf(first, second)
            val compiler = KwasmCompiler(module, KotlinGenerator())
            val only = CompilationProfile.fromRegions(store.regionProfile()!!)
            assertEquals(0, only.weight(first))
            assertEquals(5, only.weight(second))
            val result = compiler.compileModule(only, sites = sites)
            assertEquals(Compilation.Declined(Refusal.Cold), result.regions[first])
            val bytes = assertIs<Compilation.Emitted<KotlinRegion>>(result.regions[second]).bytes
            instance.invoke("test", i32(1, 2))
            val profile = CompilationProfile.fromRegions(store.regionProfile()!!)
            val parsed = CompilationProfile.parse(profile.encode(), guest(twoLoops))
            assertEquals(profile.source, parsed.source)
            assertNull(parsed.execution)
            assertEquals(2, parsed.weight(first))
            assertEquals(5, parsed.weight(second))
            val budget = compiler.compileModule(parsed, bytes, sites)
            assertEquals(second, budget.regions.keys.first())
            assertEquals(Compilation.Declined(Refusal.Budget), budget.regions[first])
            assertFailsWith<IllegalArgumentException> { CompilationProfile.parse(profile.encode(), strings) }
            assertTrue(KwasmCompiler(strings, KotlinGenerator()).compileModule(parsed, sites = emptyList()).ignoredProfile)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun changingCallRefTargetIsBoundedAndNeverBecomesMonomorphic(): Unit = runBlocking {
        val module = guest("""
            (module (type (func (result i32)))
              (func (type 0) i32.const 1)
              (func (type 0) i32.const 2)
              (elem declare func 0 1)
              (func (export "test") (param i32) (result i32)
                local.get 0 if (result (ref 0)) ref.func 0 else ref.func 1 end call_ref 0))
        """)
        for (max in 1..2) {
            val store = Store(settings.copy(instructionCosts = InstructionCostTable { 1 }))
            try {
                store.enableRegionProfiling(module, maxTargets = max)
                val instance = Instance.instantiate(store, module)
                for (i in 0..3) assertEquals(i32(2 - i % 2), instance.invoke("test", i32(i % 2)))
                val profile = store.regionProfile()!!
                val site = profile.calls.single()
                assertEquals(0x14, site.point.opcode)
                assertEquals(max, site.targets.size)
                assertEquals(4L, site.targets.values.sum() + site.overflow)
                assertEquals(if (max == 1) 2L else 0L, profile.overflowEvents)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun actualCompiledEntriesAndSideExitsAgreeWithLifetimeCounters(): Unit = runBlocking {
        val instance = instance()
        val store = instance.store
        try {
            store.enableRegionProfiling(contract)
            instance.invoke("direct", i32(2))
            instance.invoke("loop", i32(0, 128, -5))
            val stats = assertNotNull(store.compiledStats())
            val rows = store.regionProfile()!!.regions.filter { it.tier == RegionTier.Compiled }
            assertTrue(stats.entries > 1 && stats.exits > 0)
            assertEquals(stats.instructions, rows.sumOf { it.paid })
            assertEquals(stats.entries, rows.sumOf { it.entries })
            assertEquals(stats.exits, rows.sumOf { it.exits.values.sum() })
            assertEquals(stats.entries, rows.sumOf { it.lengths.values.sum() })
        } finally {
            store.cancel()
        }
    }

    @Test
    fun isolatedLoopsHaveSeparateEntriesAndRefusals(): Unit = runBlocking {
        val module = Module.decode(regionBytes)
        val store = Store(settings.copy(initialFuel = 88))
        try {
            store.enableRegionProfiling(module)
            assertTrue(Regions.install(store, module))
            assertEquals(i32(160), Instance.instantiate(store, module).invoke("mix", i32(4)))
            val rows = store.regionProfile()!!.regions.filter { it.tier == RegionTier.Compiled }
            assertEquals(setOf(listOf(2), listOf(6)), rows.map { it.region.path }.toSet())
            assertEquals(store.compiledStats()!!.entries, rows.sumOf { it.entries })
            assertTrue(rows.all { it.paid > 0 })
        } finally {
            store.cancel()
        }
    }

    @Test
    fun registerAccountingIncludesCachedLeafAndRejectsUnsupportedRoot(): Unit = runBlocking {
        val module = guest("""
            (module (memory 1)
              (func (param i32) (result i32) local.get 0 i32.const 5 i32.add i32.const 2 i32.add)
              (func (export "test") (result i32) memory.size call 0 call 0))
        """)
        val store = Store(settings)
        try {
            store.enableRegionProfiling(module)
            val instance = Instance.instantiate(store, module)
            repeat(2) { assertEquals(i32(15), instance.invoke("test")) }
            val profile = store.regionProfile()!!
            val rejected = profile.regions.single { it.region.function == 1 }
            assertEquals(2L, rejected.noPlan)
            assertEquals(0L, rejected.entries)
            val loop = profile.regions.single { it.region.function == 0 }
            assertEquals(4L, loop.entries)
            assertEquals(4L, loop.completed)
            assertEquals(20L, loop.paid)
            assertEquals(26L, settings.initialFuel - store.fuel)
        } finally {
            store.cancel()
        }
    }
}
