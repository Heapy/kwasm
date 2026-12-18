package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.GcHeapStats
import io.heapy.kwasm.GcTraceStats
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstantiationFailure
import io.heapy.kwasm.LinkException
import io.heapy.kwasm.Linker
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class GcHeapTest {
    private fun store(bytes: Long) = Store(StoreConfig(
        canonicalizeNaNs = true,
        limits = ExecutionLimits(maxGcHeapBytes = bytes),
    ))

    private fun module(wat: String) = Module.decode(WatComposer.compose("(module $wat)"))

    private fun imports(module: Module, park: Boolean = false) =
        ResolvedImports(functions = listOf(HostImport(module.functionType(0)) {
            if (park) awaitCancellation()
            emptyList()
        }))

    private suspend fun capture(module: Module, limit: Long, expected: GcHeapStats): ByteArray = withTimeout(30_000L) {
        val source = Instance(store(limit), module, imports(module, park = true))
        val execution = async { source.invoke("run") }
        try {
            source.store.awaitSnapshotCapturable()
            assertEquals(expected, source.store.gcHeapStats())
            KwasmSnapshot.capture(source)
        } finally {
            execution.cancelAndJoin()
        }
    }

    private val arrays = module("""
        (type (array (mut i32)))
        (global (mut (ref null 0)) (ref.null 0))
        (func (export "save")
          (global.set 0 (array.new_default 0 (i32.const 4))))
        (func (export "clear")
          (global.set 0 (ref.null 0)))
        (func (export "temporary") (local i32)
          (loop
            (drop (array.new_default 0 (i32.const 4)))
            (local.set 0 (i32.add (local.get 0) (i32.const 1)))
            (br_if 0 (i32.lt_u (local.get 0) (i32.const 100)))))
        (func (export "local") (local (ref null 0))
          (local.set 0 (array.new_default 0 (i32.const 4)))
          (drop (array.new_default 0 (i32.const 4))))
        (func (export "consumed")
          (drop (array.len (array.new_default 0
            (array.len (array.new_default 0 (i32.const 4)))))))
        (func (export "stack") (result (ref 0) (ref 0))
          (array.new_default 0 (i32.const 4))
          (array.new_default 0 (i32.const 4)))
        (func (export "export") (result (ref 0))
          (array.new_default 0 (i32.const 4)))
        (func (export "import") (param (ref 0))
          (drop (array.new_default 0 (i32.const 4))))
    """)

    @Test
    fun quotaCountersDistinguishAllocationPressureFromManualInspection(): Unit = runBlocking {
        val limited = store(32)
        val instance = Instance(limited, arrays, ResolvedImports())
        instance.invoke("temporary")
        val work = limited.gcTraceStats()
        assertEquals(99, work.pressureTraces)
        assertEquals(0, work.visitedNodes)
        assertEquals(0, limited.gcHeapStats().liveBytes)
        assertEquals(work, limited.gcTraceStats())
        instance.invoke("save")
        assertEquals(32, limited.gcHeapStats().liveBytes)
        assertEquals(0, limited.gcTraceStats().visitedNodes)
        val unlimited = Instance(arrays)
        unlimited.invoke("temporary")
        assertEquals(GcTraceStats(0, 0, 0, 0), unlimited.store.gcTraceStats())
    }

    @Test
    fun pressureCountsOnlyReachableObjectsAcrossInstancesAndHostReentry(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { store(-1) }
        val store = store(32)
        val a = Instance(store, arrays, ResolvedImports())
        val b = Instance(store, arrays, ResolvedImports())
        a.invoke("temporary")
        assertEquals(GcHeapStats(0, 0, 0, 0, 100, 3200), store.gcHeapStats())
        a.invoke("save")
        assertEquals(32, store.gcHeapStats().liveBytes)
        val exhausted = assertFailsWith<WasmTrap> { b.invoke("save") }
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, exhausted.kind)
        assertEquals(
            "guest heap exhausted: live 32 + requested 32 exceeds 32 bytes",
            exhausted.message?.substringBefore(" in "),
        )
        assertEquals(Value.NULL_GC, b.globals.single().value)
        a.invoke("clear")
        b.invoke("consumed")
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { b.invoke("stack") }.kind)
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { b.invoke("local") }.kind)
        val escaped = a.invoke("export")
        assertEquals(0, store.gcHeapStats().liveBytes)
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { b.invoke("import", escaped) }.kind)
        b.invoke("save")
        val small = Instance(store(31), arrays, ResolvedImports())
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { small.invoke("import", escaped) }.kind)
        assertEquals(0, small.store.gcHeapStats().allocatedObjects)
    }

    @Test
    fun exceptionRetainsItsPayloadAndRethrowDoesNotAllocateAgain(): Unit = runBlocking {
        val module = module("""
            (type (array i32))
            (tag (param (ref 0)))
            (global (mut exnref) (ref.null exn))
            (func (export "save")
              (global.set 0 (block (result exnref)
                (try_table (catch_all_ref 0)
                  (throw 0 (array.new_default 0 (i32.const 4))))
                unreachable)))
            (func (export "rethrow") (result i32)
              (array.len (block (result (ref 0))
                (try_table (catch 0 0) (throw_ref (global.get 0)))
                unreachable)))
            (func (export "clear") (global.set 0 (ref.null exn)))
        """)
        val small = Instance(store(63), module, ResolvedImports())
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { small.invoke("save") }.kind)
        assertEquals(GcHeapStats(0, 0, 0, 0, 1, 32), small.store.gcHeapStats())
        val instance = Instance(store(64), module, ResolvedImports())
        instance.invoke("save")
        assertEquals(listOf(Value.I32(4)), instance.invoke("rethrow"))
        assertEquals(GcHeapStats(64, 1, 0, 1, 2, 64), instance.store.gcHeapStats())
        instance.invoke("clear")
        assertEquals(0, instance.store.gcHeapStats().liveBytes)
    }

    @Test
    fun hostResultsUseTheExactImportTypeAndAreCheckedBeforeGuestExecution(): Unit = runBlocking {
        val consumer = module("""
            (type (array (mut i32)))
            (import "host" "get" (func (result (ref 0))))
            (func (export "length") (result i32) (array.len (call 0)))
        """)
        val source = Instance(store(32), arrays, ResolvedImports())
        val exported = source.invoke("export")
        source.store.cancel()
        val type = consumer.functionType(0)
        val linker = Linker().defineFunction("host", "get", type) { exported }
        val small = linker.instantiate(consumer, store(31))
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { small.invoke("length") }.kind)
        assertEquals(0, small.store.gcHeapStats().allocatedObjects)
        val target = linker.instantiate(consumer, store(32))
        assertEquals(listOf(Value.I32(4)), target.invoke("length"))
        // The array survives its source. Its type still denotes i32 elements in the original type space.
        val incompatible = module("""
            (type (array (mut i64)))
            (func (export "length") (param (ref 0)) (result i32) (array.len (local.get 0)))
        """)
        assertFailsWith<LinkException> { Instance(incompatible).invoke("length", exported) }
        // Copying a signature loses its definition context. Its indices cannot be assumed local.
        assertFailsWith<LinkException> {
            Linker().defineFunction("host", "get", type.copy()) { exported }.instantiate(consumer)
        }
    }

    @Test
    fun restoringFrameOnlyRootsInvalidatesAnIdleStoresBound(): Unit = runBlocking {
        val module = module("""
            (type (array i32))
            (import "host" "park" (func))
            (func (export "empty"))
            (func (export "run") (local (ref null 0))
              (local.set 0 (array.new_default 0 (i32.const 4)))
              (call 0)
              (drop (array.new_default 0 (i32.const 4)))
              (drop (array.len (local.get 0))))
        """)
        val bytes = capture(module, 32, GcHeapStats(32, 1, 0, 0, 1, 32))
        val target = Instance(store(32), module, imports(module))
        target.invoke("empty")
        KwasmSnapshot.restore(bytes, target)
        val trap = assertFailsWith<WasmTrap> { target.resume() }
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
        assertEquals(0, target.store.gcHeapStats().allocatedObjects)
    }

    @Test
    fun pendingArgumentIsARootUntilTheImportReturns(): Unit = runBlocking {
        val module = module("""
            (type (array i32))
            (import "host" "park" (func (param (ref 0))))
            (func (export "run")
              (call 0 (array.new_default 0 (i32.const 4)))
              (drop (array.new_default 0 (i32.const 4))))
        """)
        val bytes = capture(module, 32, GcHeapStats(32, 1, 0, 0, 1, 32))
        val restored = KwasmSnapshot.restore(bytes, module, store(32), imports(module))
        assertEquals(GcHeapStats(32, 1, 0, 0, 0, 0), restored.store.gcHeapStats())
        restored.resume()
        assertEquals(GcHeapStats(0, 0, 0, 0, 1, 32), restored.store.gcHeapStats())
    }

    @Test
    fun cyclicReferencesAndExternalizedAliasesCountOnceUntilLastRootIsRemoved(): Unit = runBlocking {
        val module = module("""
            (type (struct (field (mut anyref))))
            (global (mut (ref null 0)) (ref.null 0))
            (table 1 externref)
            (func (export "cycle")
              (global.set 0 (struct.new_default 0))
              (struct.set 0 0 (global.get 0) (global.get 0))
              (table.set (i32.const 0) (extern.convert_any (global.get 0))))
            (func (export "dropGlobal") (global.set 0 (ref.null 0)))
            (func (export "dropTable") (table.set (i32.const 0) (ref.null extern)))
        """)
        val store = store(24)
        val instance = Instance(store, module, ResolvedImports())
        instance.invoke("cycle")
        assertEquals(GcHeapStats(24, 0, 1, 0, 1, 24), store.gcHeapStats())
        instance.invoke("dropGlobal")
        assertEquals(24, store.gcHeapStats().liveBytes)
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertFailsWith<WasmTrap> { instance.invoke("cycle") }.kind)
        instance.invoke("dropTable")
        assertEquals(0, store.gcHeapStats().liveBytes)
        instance.invoke("cycle")
        assertEquals(48, store.gcHeapStats().allocatedBytes)
    }

    @Test
    fun nestedInstantiationCountsEarlierGlobalsAndTheCompleteConstantOperand() {
        val outer = module("""
            (type (array i32))
            (type (struct (field anyref)))
            (global (ref 0) (array.new_default 0 (i32.const 1)))
            (global (ref 1) (struct.new 1 (array.new_default 0 (i32.const 1))))
        """)
        val sibling = module("""
            (type (array i32))
            (global (ref 0) (array.new_default 0 (i32.const 1)))
        """)
        // Two arrays at 20 bytes and their 24-byte parent. The sibling needs 20 more.
        for (limit in listOf(83L, 84L)) {
            lateinit var store: Store
            var visits = 0
            val listener = object : ExecutionListener {
                override fun onStructAllocated(type: StructType) {
                    visits++
                    if (limit == 84L) {
                        Instance.instantiate(store, sibling)
                    } else {
                        val failure = assertFailsWith<InstantiationFailure> { Instance.instantiate(store, sibling) }
                        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, (failure.cause as WasmTrap).kind)
                    }
                }
            }
            store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = limit), listener = listener))
            try {
                Instance.instantiate(store, outer)
                assertEquals(1, visits)
                assertEquals(if (limit == 84L) 84L else 64L, store.gcHeapStats().liveBytes)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun allocationListenersSeeTheCompletedGuestResultBeforeItEntersAGlobal(): Unit = runBlocking {
        val guest = module("""
            (type (array anyref))
            (global (mut anyref) (ref.null any))
            (func (export "keep") (global.set 0 (array.new_fixed 0 1 (ref.null any))))
            (func (export "drop") (global.set 0 (ref.null any)))
        """)
        val sibling = module("""
            (type (struct (field anyref)))
            (global (ref 0) (struct.new_default 0))
        """)
        lateinit var store: Store
        var visits = 0
        val listener = object : ExecutionListener {
            override fun onArrayAllocated(type: ArrayType, length: Int) {
                visits++
                val failure = assertFailsWith<InstantiationFailure> { Instance.instantiate(store, sibling) }
                assertEquals(TrapKind.GC_HEAP_EXHAUSTED, (failure.cause as WasmTrap).kind)
            }
        }
        store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = 24), listener = listener))
        try {
            val instance = Instance.instantiate(store, guest)
            instance.invoke("keep")
            assertEquals(1, visits)
            assertEquals(24L, store.gcHeapStats().liveBytes)
            instance.invoke("drop")
            Instance.instantiate(store, sibling)
            assertEquals(24L, store.gcHeapStats().liveBytes)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun restorationAndInterruptedInitializationShareOneLiveBudget(): Unit = runBlocking {
        val parked = module("""
            (type (array i32))
            (import "host" "park" (func))
            (global (ref 0) (array.new_default 0 (i32.const 2)))
            (func (export "run") (call 0))
        """)
        val starting = module("""
            (type (struct (field anyref)))
            (global (ref 0) (struct.new_default 0))
            (global (ref 0) (struct.new_default 0))
        """)
        // The restored array and each struct cost 24 bytes. A restore during the first
        // allocation must count that struct, and the next allocation must count the array.
        for (limit in listOf(47L, 48L)) {
            val bytes = capture(parked, limit, GcHeapStats(24, 1, 0, 0, 1, 24))
            lateinit var target: Store
            var restored: Instance? = null
            fun restore() = KwasmSnapshot.restore(bytes, parked, target, imports(parked))
            val listener = object : ExecutionListener {
                override fun onStructAllocated(type: StructType) {
                    if (limit == 47L) assertFailsWith<SnapshotStateException> { restore() }
                    else if (restored == null) restored = restore()
                }
            }
            target = Store(StoreConfig(
                canonicalizeNaNs = true,
                limits = ExecutionLimits(maxGcHeapBytes = limit),
                listener = listener,
            ))
            try {
                val failure = assertFailsWith<InstantiationFailure> { Instance.instantiate(target, starting) }
                assertEquals(TrapKind.GC_HEAP_EXHAUSTED, (failure.cause as WasmTrap).kind)
                assertEquals(limit == 48L, target.hasRestoredExecution)
                assertEquals(if (limit == 48L) 24L else 0L, target.gcHeapStats().liveBytes)
                (restored ?: restore()).resume()
                assertEquals(24L, target.gcHeapStats().liveBytes)
            } finally {
                target.cancel()
            }
        }
    }

    @Test
    fun constantExpressionsCountOperandsAndPartiallyBuiltElementSegments() {
        val nested = module("""
            (type (array i32))
            (type (struct (field anyref) (field anyref)))
            (global (ref 1) (struct.new 1 (array.new_default 0 (i32.const 1)) (array.new_default 0 (i32.const 1))))
        """)
        val passive = module("""
            (type (array i32))
            (elem (ref 0) (array.new_default 0 (i32.const 1)) (array.new_default 0 (i32.const 1)))
        """)
        for ((module, bytes) in listOf(nested to 72L, passive to 40L)) {
            val store = store(bytes)
            Instance(store, module, ResolvedImports())
            assertEquals(bytes, store.gcHeapStats().liveBytes)
            val failure = assertFailsWith<InstantiationFailure> { Instance(store(bytes - 1), module, ResolvedImports()) }
            assertEquals(TrapKind.GC_HEAP_EXHAUSTED, (failure.cause as WasmTrap).kind)
        }
    }

    @Test
    fun freshRestoreDoesNotRecreateAndChargeDiscardedInitializers(): Unit = runBlocking {
        val module = module("""
            (type (array i32))
            (import "host" "park" (func))
            (global (mut (ref null 0)) (array.new_default 0 (i32.const 12)))
            (func (export "run")
              (global.set 0 (ref.null 0))
              (call 0)
              (global.set 0 (array.new_default 0 (i32.const 4))))
        """)
        val bytes = capture(module, 64, GcHeapStats(0, 0, 0, 0, 1, 64))
        val target = store(64)
        Instance(target, arrays, ResolvedImports()).invoke("save")
        // The 64-byte initializer would exceed the 32 bytes left in this store.
        val restored = KwasmSnapshot.restore(bytes, module, target, imports(module))
        assertEquals(GcHeapStats(32, 1, 0, 0, 1, 32), target.gcHeapStats())
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        restored.resume()
        assertEquals(GcHeapStats(64, 2, 0, 0, 2, 64), target.gcHeapStats())
    }

    @Test
    fun restoreReplacesSharedRootsButKeepsIndependentSiblingReferences(): Unit = runBlocking {
        val producer = module("""
            (type (struct))
            (import "host" "park" (func))
            (global (mut anyref) (ref.null any))
            (table 1 externref)
            (func (export "allocate")
              (global.set 0 (struct.new_default 0))
              (table.set (i32.const 0) (extern.convert_any (global.get 0))))
            (func (export "run") (call 1) (call 0))
        """)
        val consumer = module("""
            (import "guest" "root" (global (mut anyref)))
            (import "guest" "aliases" (table 1 externref))
            (global (mut anyref) (ref.null any))
            (func (export "keep") (global.set 1 (global.get 0)))
            (func (export "drop") (global.set 1 (ref.null any)))
        """)
        val bytes = capture(producer, 16, GcHeapStats(16, 0, 1, 0, 1, 16))
        val store = store(16)
        val target = Instance(store, producer, imports(producer))
        val sibling = Instance(store, consumer, ResolvedImports(tables = target.tables, globals = target.globals))
        target.invoke("allocate")
        val old = target.globals.single().value
        sibling.invoke("keep")
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertSame(old, sibling.globals[0].value)
        sibling.invoke("drop")
        KwasmSnapshot.restore(bytes, target)
        assertSame(target.globals.single().value, sibling.globals[0].value)
        assertNotSame(old, sibling.globals[0].value)
        assertEquals(16, store.gcHeapStats().liveBytes)
        assertContentEquals(bytes, KwasmSnapshot.capture(target))
        target.resume()
    }

    @Test
    fun parkedArgumentsAndRestoredAliasesShareOneBudgetAndRestoreIsTransactional(): Unit = runBlocking {
        val module = module("""
            (type (array (mut i8)))
            (import "host" "park" (func (param anyref)))
            (global (mut anyref) (ref.null any))
            (func (export "run")
              (global.set 0 (array.new_default 0 (i32.const 16)))
              (call 0 (global.get 0))
              (global.set 0 (ref.null any))
              (drop (array.new_default 0 (i32.const 16))))
        """)
        val bytes = capture(module, 32, GcHeapStats(32, 1, 0, 0, 1, 32))
        val target = Instance(store(32), module, imports(module))
        val other = Instance(target.store, arrays, ResolvedImports())
        other.invoke("save")
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertEquals(Value.NULL_GC, target.globals.single().value)
        other.invoke("clear")
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, store(33), imports(module)) }
        val config = sectionPayloadOffset(bytes, 1)
        val small = bytes.copyOf().apply { this[config + 16] = 31 }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(small, module, store(31), imports(module)) }
        val invalid = bytes.copyOf().apply { this[config + 23] = -1 }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(invalid, target) }
        KwasmSnapshot.restore(bytes, target)
        assertEquals(32, target.store.gcHeapStats().liveBytes)
        assertSame(
            (target.globals.single().value as Value.Ref.Gc).value,
            (target.store.pendingImport!!.arguments.single() as Value.Ref.Gc).value,
        )
        assertContentEquals(bytes, KwasmSnapshot.capture(target))
        target.resume()
        assertEquals(0, target.store.gcHeapStats().liveBytes)
    }
}
