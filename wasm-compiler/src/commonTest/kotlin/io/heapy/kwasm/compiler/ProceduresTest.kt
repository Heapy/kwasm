package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Interprocedural
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.*

class ProceduresTest {
    @Test
    fun tableAndStackGuardsRunBeforeTheCallCheckpoint(): Unit = runBlocking {
        val store = Store(settings)
        store.enableProfiling()
        assertTrue(Interprocedural.install(store, contract))
        val guest = Instance.instantiate(store, contract, imports())
        val table = guest.exportedTable("targets")!!
        assertEquals(i32(22), guest.invoke("indirect", i32(7)))
        assertEquals(1L, store.compiledStats()!!.entries)
        assertEquals(0L, store.compiledStats()!!.exits)
        assertEquals(1L, store.functionProfile(contract, index("leaf"))!!.entries)
        table.set(0, Value.Ref.Func(index("direct"), guest))
        assertEquals(i32(23), guest.invoke("indirect", i32(7)))
        assertEquals(1L, store.compiledStats()!!.exits)
        val other = Instance.instantiate(store, contract, imports())
        table.set(0, Value.Ref.Func(index("leaf"), other))
        assertEquals(i32(22), guest.invoke("indirect", i32(7)))
        assertEquals(2L, store.compiledStats()!!.exits)
        table.set(0, Value.Ref.Func(index("wide"), guest))
        assertFailsWith<WasmTrap> { guest.invoke("indirect", i32(7)) }
        assertEquals(3L, store.compiledStats()!!.exits)
        store.cancel()
    }

    @Test
    fun checkedMemoryLeafAndPollLeaveTheExactFuelPrefix(): Unit = runBlocking {
        suspend fun capture(artifact: CompiledModule?, prefix: Long): Pair<ByteArray, Long> = coroutineScope {
            val guest = instance(settings.copy(
                initialFuel = prefix, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ), artifact)
            val store = guest.store
            try {
                val pending = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("inlineLoop", i32(5)) }
                assertFalse(pending.isCompleted)
                store.awaitSnapshotCapturable()
                val image = KwasmSnapshot.capture(guest)
                store.addFuel(100)
                assertEquals(i32(45), pending.await())
                image to store.fuel
            } finally {
                store.cancel()
            }
        }
        val fast = instance(artifact = Interprocedural.artifact)
        assertEquals(i32(45), fast.invoke("inlineLoop", i32(5)))
        val cost = settings.initialFuel - fast.store.fuel
        val stats = fast.store.compiledStats()!!
        assertEquals(1, stats.entries)
        assertEquals(cost, stats.instructions)
        assertEquals(4, stats.backedges)
        assertEquals(i32(0), fast.invoke("pair", i32(7)))
        assertEquals(0L, fast.store.compiledStats()!!.exits)
        assertFailsWith<WasmTrap> { fast.invoke("read", i32(65535)) }
        assertEquals(1, fast.effects)
        assertTrue(fast.store.compiledStats()!!.exits > 0)
        fast.store.cancel()
        for (prefix in 0L until cost) {
            val (expected, fuel) = capture(null, prefix)
            val (image, left) = capture(Interprocedural.artifact, prefix)
            assertContentEquals(expected, image, "prefix=$prefix")
            assertEquals(fuel, left)
        }
    }

    @Test
    fun inliningConstantsDeadCodeAndChecksAreSeparatelyControllable() {
        fun compile(passes: ModulePasses) = KwasmCompiler(contract, KotlinGenerator(modulePasses = passes)).compileModule()
        fun ModuleCompilation<KotlinRegion>.body(name: String) = emitted.single { it.layout.function == index(name) }.source
        val all = ModulePasses()
        val on = compile(all)
        assertEquals(1, on.refusals[Refusal.Unreachable])
        assertEquals(null, compile(all.copy(deadFunctions = false)).refusals[Refusal.Unreachable])
        assertTrue("enterLeaf" in on.body("direct"))
        assertFalse("enterLeaf" in compile(all.copy(inlineLeaves = false)).body("direct"))
        assertFalse("enterLeaf" in on.body("recur"))
        assertTrue("matchesTable" in on.body("indirect"))
        assertFalse("enterLeaf" in compile(all.copy(guardedTables = false)).body("indirect"))
        assertTrue("(21)" in on.body("fold"))
        assertTrue("globalI32" in compile(all.copy(constants = false)).body("fold"))
        fun checks(result: ModuleCompilation<KotlinRegion>) = result.body("pair").lines().count { "f.byteSize" in it }
        assertEquals(1, checks(on))
        assertEquals(3, checks(compile(all.copy(redundantChecks = false))))
        val loops = compile(all.copy(loopsOnly = true))
        assertEquals(setOf(index("loop"), index("inlineLoop")), loops.emitted.map { it.layout.function }.toSet())
    }

    @Test
    fun moduleReachabilityIncludesPassiveTargetsInitializersAndExports() {
        val bytes = WatComposer.compose("""
            (module
              (func (export "root") call 1)
              (func) (func) (func) (func) (func)
              (elem func 2)
              (global funcref (ref.func 3))
              (start 4))
        """)
        val module = Module.decode(bytes)
        assertEquals(setOf(0, 1, 2, 3, 4), module.reachableFunctions())
    }

    @Test
    fun profileChoosesTheHotLeafWithinTheExpansionCap() {
        val bodies = (0..3).joinToString("\n") { "(func (param i32) (result i32) local.get 0" +
            " i32.const 1 i32.add".repeat(9) + ")" }
        val bytes = WatComposer.compose("""(module
            $bodies
            (func (export "root") (param i32) (result i32)
              local.get 0 call 0 call 1 call 2 call 3))""")
        val module = Module.decode(bytes)
        val compiler = KwasmCompiler(module, KotlinGenerator(modulePasses = ModulePasses()))
        val counts = "kwasm-profile-1 ${compiler.id.moduleSha256}\n0 1 0\n1 1 0\n2 2 0\n3 20 0\n4 4 0\n"
        val trained = compiler.compileModule(CompilationProfile.parse(counts))
        fun sites(module: ModuleCompilation<KotlinRegion>): List<Int> = module.emitted.single { it.layout.function == 4 }
            .source.lines().filter { "enterLeaf" in it }.map { it.substringAfter(", ").substringBefore(",").toInt() }
        assertEquals(listOf(0, 1), sites(compiler.compileModule()))
        assertEquals(listOf(2, 3), sites(trained))
    }
}
