package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.*

class IndexedStoreTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (type @bytes (array (mut i8)))
          (type @box (struct (field (ref @bytes))))
          (type @links (array (mut eqref)))
          (type @wide (array (mut v128)))
          (type @setter (func (param (ref @wide) i32 v128)))
          (elem declare func @setWide)
          (global @data (ref @bytes) (array.new_default @bytes (i32.const 2)))
          (func @setWide (type @setter)
            local.get 0 local.get 1 local.get 2 array.set @wide)
          (func (export "wide") (param v128) (result v128) (local (ref @wide))
            i32.const 1 array.new_default @wide local.tee 1
            i32.const 0 local.get 0 ref.func @setWide call_ref @setter
            local.get 1 i32.const 0 array.get @wide)
          (func @guard (param i32 i32)
            local.get 0 local.get 1
            local.get 0 local.get 1 i32.ge_u if unreachable end
            i32.ge_s if unreachable end)
          (func (export "peek") (result i32)
            global.get @data i32.const 1 array.get_u @bytes)
          (func @write (param (ref null @box) i32 i32)
            local.get 1 local.get 0 struct.get @box 0 array.len call @guard
            local.get 0 struct.get @box 0 local.get 1 local.get 2 array.set @bytes nop)
          (func (export "put") (param i32) (result i32 i32)
            i32.const 9 global.get @data struct.new @box local.get 0 i32.const 511 call @write
            global.get @data i32.const 1 array.get_u @bytes)
          (func (export "null")
            ref.null @box i32.const 0 i32.const 3 call @write)
          (func @unguarded (param (ref @bytes) i32 i32)
            local.get 0 local.get 1 local.get 2 array.set @bytes)
          (func (export "bounds")
            global.get @data i32.const -1 i32.const 4 call @unguarded)
          (func @writeTrap (param (ref @bytes) i32 i32)
            local.get 0 local.get 1 local.get 2 array.set @bytes unreachable)
          (func (export "lateTrap")
            global.get @data i32.const 1 i32.const 257 call @writeTrap)
          (func @twice (param (ref @bytes) i32 i32)
            local.get 0 local.get 1 local.get 2 array.set @bytes
            local.get 0 local.get 1 i32.const 7 array.set @bytes)
          (func (export "effects") (result i32)
            global.get @data i32.const 1 i32.const 9 call @twice
            global.get @data i32.const 1 array.get_u @bytes)
          (func @link (param i32 (ref @links) eqref)
            local.get 1 local.get 0 local.get 2 array.set @links return)
          (func (export "cycle") (result i32) (local (ref @links))
            i32.const 1 array.new_default @links local.set 0
            i32.const 0 local.get 0 local.get 0 call @link
            local.get 0 local.get 0 i32.const 0 array.get @links ref.eq))
    """.trimIndent().replace('@', '$')))

    private val vector = listOf(Value.V128(ByteArray(16) { (it * 31 + 1).toByte() }))

    private data class Result(
        val result: List<Value>?, val trap: TrapKind?, val frames: List<GuestStackFrame>, val cost: Long,
    )

    private suspend fun run(
        name: String, args: List<Value>, stepped: Boolean, stores: Boolean, hits: Long, config: StoreConfig = settings,
    ): Result {
        val store = Store(config.copy(listener = if (stepped) StepInterpreter else null))
        try {
            if (!stepped) store.enableIndexedAccess(stores)
            store.enableRegionProfiling(module)
            val guest = Instance.instantiate(store, module)
            var trap: WasmTrap? = null
            val result = try { guest.invoke(name, args) } catch (failure: WasmTrap) { trap = failure; null }
            assertEquals(hits, store.regionProfile()!!.regions.filter { it.tier == RegionTier.IndexedStore }
                .sumOf { it.completed }, name)
            val outcome = Result(result, trap?.kind, trap?.guestStack.orEmpty(), config.initialFuel - store.fuel)
            if (name == "put" && trap != null) assertEquals(i32(0), guest.invoke("peek", emptyList()))
            if (name == "lateTrap") {
                assertEquals(TrapKind.UNREACHABLE, trap?.kind)
                assertEquals(i32(1), guest.invoke("peek", emptyList()))
            }
            return outcome
        } finally {
            store.cancel()
        }
    }

    @Test
    fun onlyAValidatedTerminalStoreCanCommit(): Unit = runBlocking {
        suspend fun check(name: String, args: List<Value>, hits: Long, expected: List<Value>?, config: StoreConfig = settings) {
            val reference = run(name, args, true, false, 0, config)
            assertEquals(expected, reference.result)
            if (expected == null) assertNotNull(reference.trap)
            assertEquals(reference, run(name, args, false, false, 0, config))
            assertEquals(reference, run(name, args, false, true, hits, config))
        }
        check("put", i32(1), 1, i32(9, 255))
        check("cycle", emptyList(), 1, i32(1))
        check("wide", vector, 1, vector)
        check("put", i32(2), 0, null)
        check("null", emptyList(), 0, null)
        check("bounds", emptyList(), 0, null)
        check("effects", emptyList(), 0, i32(7))
        check("lateTrap", emptyList(), 0, null)
        check("put", i32(0), 0, null, settings.copy(limits = ExecutionLimits(maxFrames = 2)))
        check("put", i32(1), 0, i32(9, 255), settings.copy(instructionCosts = InstructionCostTable { 2L }))
    }

    @Test
    fun indirectStoresPreserveNumericBitsAndTheCallerPrefix(): Unit = runBlocking {
        suspend fun check(kind: String, bits: String, raw: Value, expected: Value = raw) {
            val payload = if (kind == "i16") "i32" else kind
            val storeAs = if (payload == bits) "" else "${payload}.reinterpret_${bits}"
            val loadAs = if (payload == bits) "" else "${bits}.reinterpret_${payload}"
            val load = if (kind == "i16") "array.get_s" else "array.get"
            val code = Module.decode(WatComposer.compose("""
                (module
                  (type @a (array (mut $kind)))
                  (type @setter (func (param i32 (ref @a) $payload)))
                  (table funcref (elem @set))
                  (func @set (type @setter)
                    local.get 1 local.get 0 local.get 2 array.set @a)
                  (func (export "put") (param $bits) (result i32 $bits) (local (ref @a))
                    i32.const 42
                    i32.const 0 i32.const 1 array.new_default @a local.tee 1
                    local.get 0 $storeAs i32.const 0 call_indirect (type @setter)
                    local.get 1 i32.const 0 $load @a $loadAs))
            """.trimIndent().replace('@', '$')))
            suspend fun invoke(stepped: Boolean): Long {
                val store = Store(settings.copy(listener = if (stepped) StepInterpreter else null))
                try {
                    if (!stepped) store.enableIndexedAccess(stores = true)
                    store.enableRegionProfiling(code)
                    val guest = Instance.instantiate(store, code)
                    assertEquals(listOf(Value.I32(42), expected), guest.invoke("put", listOf(raw)))
                    val hits = store.regionProfile()!!.regions.filter { it.tier == RegionTier.IndexedStore }
                        .sumOf { it.completed }
                    assertEquals(if (stepped) 0L else 1L, hits, kind)
                    return store.fuel
                } finally {
                    store.cancel()
                }
            }
            assertEquals(invoke(true), invoke(false), kind)
        }
        check("i16", "i32", Value.I32(0x1ffff), Value.I32(-1))
        check("i32", "i32", Value.I32(Int.MIN_VALUE))
        check("i64", "i64", Value.I64(Long.MIN_VALUE + 42))
        check("f32", "i32", Value.I32(0x7fc12345))
        check("f64", "i64", Value.I64(0x7ff8_1234_5678_9abcL))
        check("f64", "i64", Value.I64(Long.MIN_VALUE))
    }

    @Test
    fun storeAdmissionIncludesGuardAndLiveCallerPrefix(): Unit = runBlocking {
        suspend fun check(limits: ExecutionLimits, expected: TrapKind?) {
            val config = settings.copy(limits = limits)
            val reference = run("put", i32(1), true, false, 0, config)
            assertEquals(expected, reference.trap)
            if (expected == null) assertEquals(i32(9, 255), reference.result)
            assertEquals(reference, run("put", i32(1), false, false, 0, config))
            assertEquals(reference, run("put", i32(1), false, true, if (expected == null) 1L else 0L, config))
        }
        // put → write → guard holds 1 + 3 + 2 locals, with 1 caller value live under 4 operands.
        val exact = ExecutionLimits(maxFrames = 3, maxLocalStackSlots = 6, maxValueStackSlots = 5)
        check(exact, null)
        check(exact.copy(maxFrames = 2), TrapKind.CALL_STACK_EXHAUSTED)
        check(exact.copy(maxLocalStackSlots = 5), TrapKind.CALL_STACK_EXHAUSTED)
        check(exact.copy(maxValueStackSlots = 4), TrapKind.STACK_EXHAUSTED)
    }

    @Test
    fun aPeerObservesTheWriteAtTheSameTurnOnColdRestore(): Unit = runBlocking {
        val cost = run("put", i32(1), true, false, 0).cost.toInt()
        val commit = cost - 4 // nop in the writer, then three instructions in the caller
        var hits = 0L
        suspend fun firstTurn(quantum: Int, stepped: Boolean): ByteArray {
            val store = Store(settings.copy(listener = if (stepped) StepInterpreter else null))
            try {
                if (!stepped) store.enableIndexedAccess(stores = true)
                store.enableRegionProfiling(module)
                val group = GuestThreads(store, quantum = quantum)
                val guest = Instance(store, module, ResolvedImports())
                val writer = group.start(guest, "put", i32(1))
                val reader = group.start(guest, "peek")
                assertEquals(ThreadProgress.Ready, group.run(1))
                assertEquals(settings.initialFuel - quantum, store.fuel)
                val completed = store.regionProfile()!!.regions.filter { it.tier == RegionTier.IndexedStore }
                    .sumOf { it.completed }
                if (stepped || quantum < commit) assertEquals(0L, completed)
                hits += completed
                val image = ThreadSnapshot.capture(group)
                val cold = ThreadSnapshot.restore(image, listOf(module), settings)
                try {
                    for (g in listOf(group, cold)) {
                        assertEquals(ThreadProgress.Complete, g.run())
                        assertEquals(i32(if (quantum < commit) 0 else 255), g.takeResult(reader))
                        assertEquals(i32(9, 255), g.takeResult(writer))
                        assertEquals(settings.initialFuel - cost - 3, g.store.fuel)
                    }
                } finally {
                    cold.store.cancel()
                }
                return image
            } finally {
                store.cancel()
            }
        }
        // Three instructions suffice to read the cell before the writer gets another turn.
        for (quantum in 3..cost) {
            assertContentEquals(firstTurn(quantum, true), firstTurn(quantum, false), "quantum=$quantum")
        }
        assertTrue(hits > 0)
    }

    @Test
    fun fuelStopsBeforeOrAfterOneWriteResumeWithoutCode(): Unit = runBlocking {
        for ((name, args) in listOf("put" to i32(1), "cycle" to emptyList(), "wide" to vector)) {
            val reference = run(name, args, true, false, 0)
            val count = reference.cost
            suspend fun prefix(fuel: Long, stepped: Boolean): ByteArray = coroutineScope {
                val config = settings.copy(initialFuel = fuel, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend)
                val store = Store(config.copy(listener = if (stepped) StepInterpreter else null))
                try {
                    if (!stepped) store.enableIndexedAccess(stores = true)
                    val guest = Instance.instantiate(store, module)
                    val task = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke(name, args) }
                    val image = if (fuel == count) byteArrayOf() else {
                        withTimeout(5_000) { store.awaitSnapshotCapturable() }
                        val bytes = KwasmSnapshot.capture(guest)
                        if (!stepped) {
                            val target = Store(config)
                            try {
                                val copy = KwasmSnapshot.restore(bytes, module, target)
                                target.addFuel(count - fuel)
                                assertEquals(reference.result, withTimeout(5_000) { copy.resume() })
                                assertEquals(0L, target.fuel)
                            } finally {
                                target.cancel()
                            }
                        }
                        store.addFuel(count - fuel)
                        bytes
                    }
                    assertEquals(reference.result, withTimeout(5_000) { task.await() })
                    assertEquals(0L, store.fuel)
                    image
                } finally {
                    store.cancel()
                }
            }
            for (fuel in 0L..count) assertContentEquals(prefix(fuel, true), prefix(fuel, false), "$name, fuel=$fuel")
        }
    }
}
