package io.heapy.kwasm.benchmarks

import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class CoreMarkExecutionTest {
    @Test
    fun optimizedExecutionMatchesSingleSteppingOnThePinnedModule(): Unit = runBlocking {
        val path = PlatformBinary.environment("KWASM_COREMARK_WASM")
        if (path.isNullOrBlank()) return@runBlocking
        val export = PlatformBinary.environment("KWASM_COREMARK_EXPORT") ?: "run"
        val module = Module.decode(PlatformBinary.read(path))
        val metered = StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE)
        var steps = 0L
        val scalar = metered.copy(instructionCosts = InstructionCostTable {
            steps++
            1L
        })
        val expected = run(module, export, scalar)
        assertTrue(steps > 0)
        assertEquals(steps, expected.charged)
        assertEquals(0, expected.programs)
        for (config in listOf(metered, StoreConfig())) {
            val actual = run(module, export, config)
            assertTrue(actual.programs > 0, "CoreMark must exercise register code")
            if (config.fuelEnabled) assertEquals(steps, actual.charged)
            assertTrue(
                expected.memory.contentEquals(actual.memory),
                "CoreMark memory differs, metered=" + config.fuelEnabled,
            )
        }
    }

    private class Result(val memory: ByteArray, val charged: Long, val programs: Int)

    private suspend fun run(module: Module, export: String, config: StoreConfig): Result {
        val store = Store(config)
        try {
            val instance = module.instantiateCoreMark(store, export)
            val score = (instance.invoke(export).single() as Value.F32).v
            CoreMarkFixture.requireValidScore(score)
            val memory = checkNotNull(instance.exportedMemory("memory"))
            return Result(memory.borrowBytes(), config.initialFuel - store.fuel, store.codeCacheStats().registerPrograms)
        } finally {
            store.cancel()
        }
    }
}
