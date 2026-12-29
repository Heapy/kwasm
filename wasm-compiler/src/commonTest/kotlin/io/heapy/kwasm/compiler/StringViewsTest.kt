package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.stringBytes
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.test.*
import kotlinx.coroutines.*

class StringViewsTest {
    private val module = Module.decode(stringBytes)

    private data class Result(
        val values: List<Value>?, val trap: TrapKind?, val frames: List<GuestStackFrame>, val cost: Long,
    )

    private suspend fun run(
        name: String, args: List<Value>, stepped: Boolean, config: StoreConfig = settings,
        hits: Long? = null,
    ): Result {
        val store = Store(if (stepped) config.copy(instructionCosts = InstructionCostTable { 1 }) else config)
        try {
            if (!stepped) store.enableIndexedAccess()
            if (hits != null) store.enableRegionProfiling(module)
            val guest = Instance.instantiate(store, module)
            var trap: WasmTrap? = null
            val result = try { guest.invoke(name, args) } catch (failure: WasmTrap) { trap = failure; null }
            if (hits != null) assertEquals(hits,
                store.regionProfile()!!.regions.filter { it.tier == RegionTier.Indexed }.sumOf { it.completed })
            return Result(result, trap?.kind, trap?.guestStack.orEmpty(), config.initialFuel - store.fuel)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun bothRepresentationsUseTypedDispatchAndPreserveExceptionSites(): Unit = runBlocking {
        suspend fun check(name: String, args: List<Value>, expected: Int? = null, trap: TrapKind? = null) {
            val reference = run(name, args, true)
            assertEquals(expected?.let { i32(it) }, reference.values)
            assertEquals(trap, reference.trap)
            assertEquals(reference, run(name, args, false), "$name$args")
        }
        for (left in 0..1) {
            check("capacity", i32(left), 4 + left)
            for (right in 0..1) {
                check("compare", i32(left, right, 97, 4), 1)
                check("compare", i32(left, right, 99, 4), 0)
                check("compare", i32(left, right, 99, 0), 1)
                check("compare", i32(left, right, 97, 5), trap = TrapKind.ARRAY_OUT_OF_BOUNDS)
            }
        }
        check("badCast", emptyList(), trap = TrapKind.CAST_FAILURE)
        check("null", emptyList(), trap = TrapKind.NULL_REFERENCE)
    }

    @Test
    fun indexedAccessExecuteBothTargetsAndBailOutBeforeInvalidAccess(): Unit = runBlocking {
        val store = Store(settings)
        try {
            store.enableIndexedAccess()
            store.enableRegionProfiling(module)
            val guest = Instance.instantiate(store, module)
            assertEquals(i32(1), guest.invoke("compare", i32(0, 1, 97, 4)))
            val trap = assertFailsWith<WasmTrap> { guest.invoke("compare", i32(1, 0, 97, 5)) }
            assertEquals(TrapKind.ARRAY_OUT_OF_BOUNDS, trap.kind)
            val indexed = store.regionProfile()!!.regions.filter { it.tier == RegionTier.Indexed }
            assertEquals(listOf(8L, 8L), indexed.map { it.completed }.sorted())
            assertEquals(1L, indexed.sumOf { it.refused })
        } finally {
            store.cancel()
        }
    }

    @Test
    fun onlyReadOnlyFallthroughMayBypassNestedFrames(): Unit = runBlocking {
        suspend fun check(args: List<Value>, hits: Long, expected: List<Value>?, config: StoreConfig = settings) {
            val reference = run("guarded", args, true, config)
            assertEquals(expected, reference.values)
            assertEquals(reference, run("guarded", args, false, config, hits), "args=$args")
        }
        check(i32(1, 2, 0), 1, i32(-1, 0))
        check(i32(1, 1, 0), 0, i32(-1, 1))
        check(i32(0, 1, 1), 0, i32(127, 2))
        check(i32(1, 1, 1), 0, i32(-1, 3))
        check(i32(-1, 1, 0), 0, null)
        check(i32(2, 3, 0), 0, null)
        check(i32(1, 2, 0), 0, null, settings.copy(limits = ExecutionLimits(maxFrames = 2)))
        check(i32(1, 2, 0), 0, null, settings.copy(limits = ExecutionLimits(maxLocalStackSlots = 7)))
        check(i32(1, 2, 0), 0, i32(-1, 0), settings.copy(checkpointInterval = 2))
    }

    @Test
    fun liveObjectsAndCallReferencesArePortableAtEachInstruction(): Unit = runBlocking {
        comparePrefixes("compare", i32(0, 1, 97, 2), i32(1))
        comparePrefixes("guarded", i32(1, 2, 0), i32(-1, 0))
        comparePrefixes("guarded", i32(1, 2, 1), i32(-1, 2))
    }

    private suspend fun comparePrefixes(name: String, args: List<Value>, expected: List<Value>) {
        val count = run(name, args, true).cost
        suspend fun prefix(fuel: Long, stepped: Boolean): ByteArray = coroutineScope {
            val store = Store(settings.copy(initialFuel = fuel, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
                listener = if (stepped) StepInterpreter else null))
            try {
                if (!stepped) store.enableIndexedAccess()
                val guest = Instance.instantiate(store, module)
                val execution = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke(name, args) }
                val image = if (fuel == count) byteArrayOf() else {
                    withTimeout(5_000) { store.awaitSnapshotCapturable() }
                    val bytes = KwasmSnapshot.capture(guest)
                    store.addFuel(count - fuel)
                    bytes
                }
                assertEquals(expected, withTimeout(5_000) { execution.await() })
                assertEquals(0L, store.fuel)
                image
            } finally {
                store.cancel()
            }
        }
        for (fuel in 0L..count) assertContentEquals(prefix(fuel, true), prefix(fuel, false), "fuel=$fuel")
    }
}
