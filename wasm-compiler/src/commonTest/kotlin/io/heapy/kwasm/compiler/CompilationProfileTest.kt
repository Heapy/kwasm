package io.heapy.kwasm.compiler

import io.heapy.kwasm.GuardFailure
import io.heapy.kwasm.RegionTier
import io.heapy.kwasm.StepInterpreter
import io.heapy.kwasm.fixtures.StringLoop
import io.heapy.kwasm.fixtures.StringsGuard
import io.heapy.kwasm.Instance
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Optimized
import io.heapy.kwasm.fixtures.contractBytes
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class CompilationProfileTest {
    @Test
    fun distinctSourceAndExecutionHistogramsSurviveAStoreFreeRoundTrip(): Unit = runBlocking {
        suspend fun record(stepped: Boolean, guard: Boolean = false) =
            Store(if (stepped) settings.copy(listener = StepInterpreter) else settings).let { store ->
                try {
                    if (stepped) store.enableRegionProfiling(strings)
                    val guest = store.linkStrings(when {
                        stepped -> null
                        guard -> StringsGuard.artifact
                        else -> StringLoop.artifact
                    })
                    assertEquals(i32(1), guest.invoke("compare", i32(0, 1, 97, 4)))
                    store.regionProfile()!!
                } finally {
                    store.cancel()
                }
            }

        val source = record(true)
        for (guard in listOf(false, true)) {
            val run = record(false, guard)
            val text = CompilationProfile.fromRegions(source, run).encode()
            val profile = CompilationProfile.parse(text, strings)
            assertEquals(source, profile.source)
            assertEquals(run, profile.execution)
            assertEquals(text, profile.encode())
            val checked = run.calls.filter { it.checks > 0 }
            assertEquals(2, checked.size)
            for (call in checked) {
                val stepped = source.calls.single { it.point == call.point }
                assertEquals(stepped.targets, call.targets)
                assertEquals(4L, call.checks)
                assertEquals(if (guard) mapOf(GuardFailure.NoPlan to 4L) else emptyMap(), call.misses)
            }
            val loop = run.regions.single { it.tier == RegionTier.Compiled && it.paid > 0 }
            assertEquals(if (guard) 8L else 0L, loop.exits.values.sum())
            assertEquals(loop.entries, loop.lengths.values.sum())
            assertFailsWith<IllegalArgumentException> { CompilationProfile.fromRegions(run, source) }
            assertFailsWith<IllegalArgumentException> {
                CompilationProfile.fromRegions(source, run.copy(moduleSha256 = "0".repeat(64)))
            }
        }
    }

    @Test
    fun rejectAmbiguousIncompleteAndOverflowingObservations() {
        val head = "kwasm-regions-1 " + "1".repeat(64) + "\n"
        val loop = "r 1/2.-1 Source 0 0 1 1 1 -\n"
        val run = head + loop + "execution\n"
        val ok = "r 1/2.-1 Compiled 0 1 3 2 4 0=1,2=2\n"
        val text = run + ok + "x 2/ 1 16 1\nc 1/2.-1 2 20 2 Target=1 l0=1,f0=1,f-=1\n"
        assertEquals(text, CompilationProfile.parse(text).encode())
        for (bad in listOf(
            head.replace("-1", "-0"), head + loop + loop, head + "x 0/ 0 0 0", run + loop, run + ok,
            run + "execution", run + "r 1/ Compiled 0 0 1 1 0 2=1", run + "r 1/ Compiled 0 0 1 1 1 64=1",
            run + "r 1/ Compiled 0 0 1 1 1 0=9223372036854775807,1=2",
            text + "c 1/2.-1 2 20 1 - l0=1", text.replace("Target=1", "Target=3"),
            text.replace("l0=1", "l-=1"), text.replace("Target=1", "Other=1"),
            text.replace("l0=1", "f0=1"), text.replace("2.-1", "0.".repeat(128) + "0"),
        )) {
            assertFailsWith<IllegalArgumentException> { CompilationProfile.parse(bad) }
        }
    }

    @Test
    fun trainingSelectsHotBodiesAcrossModuleObjectsWithinTheMethodBudget(): Unit = runBlocking {
        val store = Store(settings)
        store.enableProfiling()
        assertTrue(Optimized.install(store, contract))
        val guest = Instance.instantiate(store, contract, imports())
        guest.invoke("loop", i32(0, 20, 3))
        repeat(3) { guest.invoke("leaf", i32(3)) }
        val text = store.exportCompilationProfile(contract)
        assertTrue("${index("loop")} 1 9\n" in text)
        assertTrue("${index("leaf")} 3 0\n" in text)
        val profile = CompilationProfile.parse(text)
        assertEquals(text, profile.encode())
        val compiler = KwasmCompiler(Module.decode(contractBytes), KotlinGenerator())
        val loop = assertIs<Compilation.Emitted<KotlinRegion>>(compiler.compileFunction(index("loop")))
        val result = compiler.compileModule(profile, loop.bytes)
        assertFalse(result.ignoredProfile)
        assertEquals(listOf(index("loop")), result.emitted.map { it.layout.function })
        assertEquals(Compilation.Declined(Refusal.Budget), result.regions[CompilationSite(index("leaf"))])
        assertEquals(Compilation.Declined(Refusal.Cold), result.regions[CompilationSite(index("outer"))])
        assertTrue(compiler.compileModule(codeBudgetBytes = 0).emitted.isEmpty())
        val other = Module.decode(WatComposer.compose("(module (func (result i32) i32.const 5))"))
        val unmatched = KwasmCompiler(other, KotlinGenerator()).compileModule(profile)
        assertTrue(unmatched.ignoredProfile)
        assertEquals(1, unmatched.emitted.size)
        assertFailsWith<IllegalArgumentException> { CompilationProfile.parse(text + "${index("loop")} 1 9\n") }
        assertFailsWith<IllegalArgumentException> { CompilationProfile.parse(text + "0 1 -1\n") }
        store.cancel()
    }
}
