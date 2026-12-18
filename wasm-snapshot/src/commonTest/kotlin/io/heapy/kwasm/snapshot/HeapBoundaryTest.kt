package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.externalizeAny
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class HeapBoundaryTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (type (struct (field (mut anyref))))
          (type (array (mut anyref)))
          (import "host" "tick" (func))
          (global (mut anyref) (ref.null any))
          (global (ref 0) (struct.new_default 0))
          (global (ref 1) (array.new_default 1 (i32.const 1)))
          (global (mut i32) (i32.const 0))
          (table 1 2 externref)
          (func (export "run") (param i32)
            (loop
              (call 0)
              (global.set 3 (i32.add (global.get 3) (i32.const 1)))
              (br_if 0 (local.tee 0 (i32.sub (local.get 0) (i32.const 1))))))
          (func (export "fill") (param (ref 1) anyref)
            (array.fill 1 (local.get 0) (i32.const 0) (local.get 1) (i32.const 1)))
          (func (export "copy") (param (ref 1) anyref)
            (array.copy 1 1 (local.get 0) (i32.const 0)
              (array.new 1 (local.get 1) (i32.const 1)) (i32.const 0) (i32.const 1)))
          (func (export "move")
            (global.set 0 (global.get 2))
            (struct.set 0 0 (global.get 1) (global.get 0))
            (array.fill 1 (global.get 2) (i32.const 0) (global.get 1) (i32.const 1))
            (call 0))
          (func (export "accept") (param externref)))
    """.trimIndent()))

    private fun create(limit: Long = 48, tick: suspend () -> Unit = {}): Instance {
        val store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = limit)))
        return Instance(store, module, ResolvedImports(functions = listOf(HostImport(module.functionType(0)) {
            tick()
            emptyList()
        })))
    }

    private fun Instance.ref(index: Int) = globals[index].value as Value.Ref.Gc

    @Test
    fun numericCallsAndScalarGlobalWritesReuseASingleBound(): Unit = runBlocking {
        val guest = create()
        val before = guest.store.gcTraceStats()
        repeat(2) { guest.invoke("run", listOf(Value.I32(32))) }
        val after = guest.store.gcTraceStats()
        assertEquals(66, after.boundaryChecks - before.boundaryChecks)
        assertEquals(1, after.boundaryTraces - before.boundaryTraces)
        assertEquals(2, after.visitedNodes - before.visitedNodes)
        assertEquals(Value.I32(64), guest.globals[3].value)
        guest.invoke("move")
        assertEquals(after.boundaryTraces, guest.store.gcTraceStats().boundaryTraces)
        assertEquals(48, guest.store.gcHeapStats().liveBytes)
    }

    @Test
    fun incomingExternalizedReferenceRequiresAccountingEvenAfterANumericCall(): Unit = runBlocking {
        val guest = create()
        guest.invoke("run", listOf(Value.I32(1)))
        val boxed = create().ref(1).externalizeAny()
        val trap = assertFailsWith<WasmTrap> { guest.invoke("accept", listOf(boxed)) }
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
        guest.invoke("accept", listOf(Value.NULL_EXTERN))
        assertEquals(48, guest.store.gcHeapStats().liveBytes)
    }

    @Test
    fun hostCanIntroduceNewEdgesThroughEveryAliasedContainer(): Unit = runBlocking {
        val other = create(Long.MAX_VALUE)
        val extra = other.ref(1)
        val boxed = extra.externalizeAny()
        val writes = listOf<suspend (Instance) -> Unit>(
            { it.globals[0].set(extra) },
            { it.tables.single().set(0, boxed) },
            { assertEquals(1, it.tables.single().grow(1, boxed)) },
            { it.ref(1).value!![0] = extra },
            { it.ref(2).value!![0] = extra },
            { other.invoke("fill", listOf(it.ref(2), extra)) },
            { other.invoke("copy", listOf(it.ref(2), extra)) },
        )
        for ((i, write) in writes.withIndex()) {
            lateinit var guest: Instance
            var calls = 0
            guest = create {
                calls++
                write(guest)
            }
            repeat(2) {
                val trap = assertFailsWith<WasmTrap>("write $i") { guest.invoke("run", listOf(Value.I32(1))) }
                assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
                assertEquals(Value.I32(0), guest.globals[3].value)
                assertEquals(72, guest.store.gcHeapStats().liveBytes)
            }
            assertEquals(1, calls, "the failed check must also invalidate the previous bound")
        }
    }

    @Test
    fun aForeignMutableNodeCanChangeWithoutTouchingTheTargetStore(): Unit = runBlocking {
        val source = create(Long.MAX_VALUE)
        val foreign = source.ref(2)
        var calls = 0
        val guest = create(72) {
            if (++calls == 2) source.invoke("fill", listOf(foreign, source.ref(1)))
        }
        guest.globals[0].set(foreign)
        val trap = assertFailsWith<WasmTrap> { guest.invoke("run", listOf(Value.I32(2))) }
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
        assertEquals(Value.I32(1), guest.globals[3].value)
        assertEquals(96, guest.store.gcHeapStats().liveBytes)
    }

    @Test
    fun foreignGlobalWritesByAnotherGuestInvalidateTheOwningStore(): Unit = runBlocking {
        val caller = Module.decode(WatComposer.compose("""
            (module
              (import "env" "alias" (global (mut anyref)))
              (func (export "put") (param anyref) (global.set 0 (local.get 0))))
        """.trimIndent()))
        val extra = create().ref(1)
        lateinit var writer: Instance
        val guest = create { writer.invoke("put", listOf(extra)) }
        writer = Instance(caller, ResolvedImports(globals = listOf(guest.globals[0])))
        val trap = assertFailsWith<WasmTrap> { guest.invoke("run", listOf(Value.I32(1))) }
        assertEquals(TrapKind.GC_HEAP_EXHAUSTED, trap.kind)
        assertEquals(Value.I32(0), guest.globals[3].value)
    }
}
