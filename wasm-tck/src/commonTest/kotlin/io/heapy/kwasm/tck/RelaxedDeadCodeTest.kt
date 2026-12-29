package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private val relaxed = ModuleFeatures(relaxedDeadCodeValidation = true)

class RelaxedDeadCodeTest {
    @Test
    fun onlyTheCurrentFrameLosesItsOperandTypes() {
        for (body in listOf(
            "unreachable i32.const 0 i64.eqz",
            "return ref.null func i32.const 1 i32.add",
            "br 0 block (param i64) i64.eqz drop end f32.const 0",
            "unreachable if (param i32) i32.eqz drop else drop end i64.const 1",
            "unreachable loop (param i32) i32.const 1 i32.add drop end i32.const 0",
            "return_call 0 i32.const 0",
            "throw 0 i32.const 0",
            "unreachable try_table (param f32) f32.abs drop end i32.const 0",
        )) {
            val bytes = WatComposer.compose("(module (tag) (func $body))")
            assertFailsWith<InvalidModule>(body) { Module.decode(bytes) }
            val module = Module.decode(bytes, features = relaxed)
            ModuleValidator.validate(module, features = relaxed)
            assertFailsWith<InvalidModule>(body) { ModuleValidator.validate(module) }
        }
    }

    @Test
    fun neitherImmediatesNorTypesInsideNestedArmsAreRelaxed() {
        for (body in listOf(
            "unreachable local.get 0", "unreachable call 1", "unreachable br 1",
            "unreachable i32.load align=8", "unreachable i8x16.extract_lane_s 16",
            "unreachable struct.get 0 0", "unreachable throw 0",
            "(local (ref func)) unreachable local.get 0",
            "unreachable block (param i64) i32.eqz drop end",
            "unreachable if (param i32) drop else i64.eqz drop end",
            "unreachable loop i32.const 0 end",
            "block unreachable end i32.const 0",
            "block (result i32) unreachable br_table 1 0 end drop",
            "i32.const 0 br_if 0 i32.const 0",
            "i32.const 0 if unreachable else unreachable end i32.const 0",
        )) {
            val bytes = WatComposer.compose("(module (memory 1) (func $body))")
            assertFailsWith<InvalidModule>(body) { Module.decode(bytes, features = relaxed) }
        }
    }

    @Test
    fun loopCanRecoverInsideALiveFrameAfterADeadSibling(): Unit = runBlocking {
        checkRelaxedLoop()
    }
}

internal suspend fun checkRelaxedLoop(install: ((Module, Store) -> Unit)? = null) = coroutineScope {
    val bytes = WatComposer.compose("""
        (module
          (func (export "sum") (param i32) (result i32) (local i32)
            block
              br 0 i32.const 0 i64.eqz
            end
            loop
              local.get 1 local.get 0 i32.add local.set 1
              local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
            end
            local.get 1 return f64.const 0))
    """)
    assertFailsWith<InvalidModule> { Module.decode(bytes) }
    val module = Module.decode(bytes, features = relaxed)
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 16_387,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val stepped = CorpusMode.Stepped.store()
    val source = Store(config)
    val target = Store(config)
    val args = listOf(Value.I32(4096))
    try {
        val expected = Instance(stepped, module, ResolvedImports()).invoke("sum", args)
        assertEquals(listOf(Value.I32(4096 * 4097 / 2)), expected)
        source.enableProfiling()
        install?.invoke(module, source)
        val guest = Instance(source, module, ResolvedImports())
        val running = async { guest.invoke("sum", args) }
        try {
            withTimeout(15_000L) { source.awaitSnapshotCapturable() }
            assertEquals(StoreStatus.WaitingForFuel, source.status.value)
            val snapshot = KwasmSnapshot.capture(guest)
            val resumed = KwasmSnapshot.restore(snapshot, Module.decode(bytes, features = relaxed), target)
            assertContentEquals(snapshot, KwasmSnapshot.capture(resumed))
            if (install == null) {
                val profile = assertNotNull(source.executionProfile())
                assertTrue(profile.registerEntries > 0, profile.toString())
            } else {
                val stats = assertNotNull(source.compiledStats())
                assertTrue(stats.entries > 0 && stats.backedges > 0, stats.toString())
            }
            source.addFuel(50_000)
            target.addFuel(50_000)
            assertEquals(expected, running.await())
            assertEquals(expected, resumed.resume())
            assertEquals(Long.MAX_VALUE - stepped.fuel, 66_387L - source.fuel)
            assertEquals(source.fuel, target.fuel)
        } finally {
            running.cancelAndJoin()
        }
    } finally {
        stepped.cancel()
        source.cancel()
        target.cancel()
    }
}
