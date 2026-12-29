package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Regions
import io.heapy.kwasm.fixtures.regionBytes
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.*

class RegionCompilationTest {
    private val module = Module.decode(regionBytes)

    @Test
    fun loopAdmissionChecksParametersAndDeclaredLocalsButNotTheOuterResult() {
        val guest = Module.decode(WatComposer.compose("""
            (module (import "env" "host" (func))
              (func (param i32) (result f64) (local i32)
                loop local.get 0 br_if 0 end f64.const 0)
              (func (param i64) (local i32) loop nop end)
              (func (param i32) (local i32 i32) loop nop end)
              (func (param i32) (local funcref) loop nop end)
              (func (param f32) (local i32) loop nop end)
              (func (local i32 i32 i32 i32) block loop nop end end))
        """))
        fun admitted(generator: CodeGenerator<*>?) = buildList {
            guest.visitLoops(generator) { fn, path ->
                assertEquals(if (fn == 6) listOf(0, 0) else listOf(0), path)
                add(fn)
            }
        }
        assertEquals((1..6).toList(), admitted(null))
        assertEquals(listOf(1, 2, 3, 6), admitted(KotlinGenerator()))
        assertEquals(listOf(1, 2, 3, 4, 6), admitted(KotlinGenerator(references = ManagedCalls.Inline)))
        for (backend in NativeBackend.entries) {
            val expected = if (backend == NativeBackend.Patch) listOf(1, 6) else listOf(1, 3, 6)
            assertEquals(expected, admitted(NativeGenerator(backend, "linuxArm64")))
        }
        assertIs<Compilation.Emitted<KotlinRegion>>(KwasmCompiler(guest, KotlinGenerator()).compileRegion(1, listOf(0)))
    }

    @Test
    fun loopEnumerationIdentifiesDistinctArmsAndTryBodies() {
        val guest = Module.decode(WatComposer.compose("""
            (module (import "env" "host" (func))
              (func (param i32)
                local.get 0 if
                  block loop local.get 0 br_if 0 end end
                else
                  loop local.get 0 br_if 0 end
                end
                try_table loop local.get 0 br_if 0 end end))
        """))
        val paths = mutableSetOf<List<Int>?>()
        guest.visitLoops { function, path ->
            assertEquals(1, function)
            assertTrue(paths.add(path))
            if (path != null) {
                val compiler = KwasmCompiler(guest, KotlinGenerator())
                assertIs<Compilation.Emitted<KotlinRegion>>(compiler.compileRegion(function, path))
            }
        }
        assertEquals(setOf<List<Int>?>(listOf(1, 0, 0), listOf(1.inv(), 0), listOf(2, 0)), paths)
    }

    @Test
    fun isolatedLoopsShareOneBudgetWithoutChargingDuplicatesOrCallsToTheParent() {
        val compiler = KwasmCompiler(module, KotlinGenerator(modulePasses = ModulePasses(loopsOnly = true)))
        assertIs<Compilation.Declined>(compiler.compileFunction(0))
        val first = CompilationSite(0, listOf(2))
        val second = CompilationSite(0, listOf(6))
        val sites = listOf(first, first, second)
        val both = compiler.compileModule(sites = sites)
        assertEquals(2, both.emitted.map { it.layout.root }.distinct().size)
        val bytes = both.emitted.sumOf { it.source.length }
        assertEquals(2, compiler.compileModule(sites = sites, codeBudgetBytes = bytes).emitted.size)
        val limited = compiler.compileModule(sites = sites, codeBudgetBytes = bytes - 1)
        assertEquals(Compilation.Declined(Refusal.Budget), limited.regions[second])
        fun profile(edges: Int) = CompilationProfile.parse("kwasm-profile-1 ${compiler.id.moduleSha256}\n0 100 $edges\n")
        assertEquals(mapOf(Refusal.Cold to 2), compiler.compileModule(profile(0), sites = sites).refusals)
        assertEquals(2, compiler.compileModule(profile(1), sites = sites).emitted.size)
    }

    @Test
    fun bothLoopsResumeAtEverySourcePrefixAcrossMemoryGrowth(): Unit = runBlocking {
        val cost = 88L
        suspend fun run(aot: Boolean, prefix: Long): ByteArray = coroutineScope {
            val store = Store(settings.copy(initialFuel = prefix, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend))
            try {
                if (aot) assertTrue(Regions.install(store, module))
                val guest = Instance.instantiate(store, module)
                val run = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("mix", i32(4)) }
                val bytes = if (prefix == cost) byteArrayOf() else {
                    withTimeout(5_000) { store.awaitSnapshotCapturable() }
                    val image = KwasmSnapshot.capture(guest)
                    store.addFuel(cost - prefix)
                    image
                }
                assertEquals(i32(160), withTimeout(5_000) { run.await() })
                assertEquals(0L, store.fuel)
                assertEquals(131_072L, guest.memories.single().byteSize)
                if (aot && prefix == cost) assertEquals(2L, store.compiledStats()!!.entries)
                bytes
            } finally {
                store.cancel()
            }
        }
        for (prefix in 0L..cost) {
            assertContentEquals(run(false, prefix), run(true, prefix), "prefix=$prefix")
        }
    }
}
