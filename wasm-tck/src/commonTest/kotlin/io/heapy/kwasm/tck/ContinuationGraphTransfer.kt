package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

// Local type and function indices deliberately differ across the three members.
private fun segmentModule(wat: String): Module = Module.decode(
    WatComposer.compose(wat.trimIndent().replace('@', '$')),
    features = ModuleFeatures(stackSwitching = true, threads = true),
)

private fun segmentModules() = listOf(
    segmentModule("""
        (module
          (type @box (struct (field i32)))
          (type @thunk (func (result i32)))
          (tag @pause (result (ref @box)))
          (func @five (type @thunk) i32.const 5)
          (elem declare func @five)
          (func (export "read") (param (ref @thunk)) (result i32) (local (ref @thunk))
            ref.func @five local.set 1
            i32.const 7 suspend @pause struct.get @box 0 i32.add
            local.get 0 call_ref @thunk i32.add
            local.get 1 call_ref @thunk i32.add))
    """),
    segmentModule("""
        (module
          (type @pad (array i32))
          (type @box (struct (field i32)))
          (type @thunk (func (result i32)))
          (type @start (cont @thunk))
          (type @accept (func (param (ref @box)) (result i32)))
          (type @saved (cont @accept))
          (import "origin" "read" (func @read (param (ref @thunk)) (result i32)))
          (import "origin" "pause" (tag @pause (result (ref @box))))
          (func @eight (type @thunk) i32.const 8)
          (elem declare func @eight @work)
          (func @work (type @thunk) (local (ref @thunk) i32)
            i32.const 3 struct.new @box
            ref.func @eight local.tee 0 call @read
            local.get 0 call_ref @thunk i32.add local.set 1
            struct.get @box 0 local.get 1 i32.add)
          (func (export "park") (result (ref @saved))
            block @out (result (ref @saved))
              ref.func @work cont.new @start resume @start (on @pause @out)
              unreachable
            end))
    """),
    segmentModule("""
        (module
          (type @pad (struct))
          (type @thunk (func (result i32)))
          (type @box (struct (field i32)))
          (type @accept (func (param (ref @box)) (result i32)))
          (type @saved (cont @accept))
          (type @bound (cont @thunk))
          (import "middle" "park" (func @park (result (ref @saved))))
          (global @raw (mut (ref null @saved)) ref.null @saved)
          (global @task (mut (ref null @bound)) ref.null @bound)
          (func (export "save") call @park global.set @raw)
          (func (export "bind")
            i32.const 11 struct.new @box global.get @raw cont.bind @saved @bound global.set @task)
          (func (export "run") (result i32) global.get @task resume @bound))
    """),
)

private fun segmentImports(index: Int, members: List<Instance>) = when (index) {
    0 -> ResolvedImports()
    1 -> ResolvedImports(functions = listOf(members[0].functionAddress(1)), tags = members[0].tags)
    2 -> ResolvedImports(functions = listOf(members[1].functionAddress(3)))
    else -> error("unknown member")
}

private suspend fun GuestThreads.drive(name: String): List<Value> {
    val task = start(instances.last(), name)
    assertEquals(ThreadProgress.Complete, run())
    return assertNotNull(takeResult(task))
}

internal suspend fun verifySegmentTransfer(incoming: ByteArray?, quantum: Int = 1): ByteArray {
    val modules = segmentModules()
    val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 100)
    val limits = SnapshotLimits(maxFrames = 2)
    val source = GuestThreads(Store(config), quantum = quantum)
    fun restore(bytes: ByteArray) = ThreadSnapshot.restore(bytes, modules, config, limits = limits, link = ::segmentImports)
    try {
        for ((i, module) in modules.withIndex()) Instance(source.store, module, segmentImports(i, source.instances))
        assertEquals(emptyList(), source.drive("save"))
        // The middle member owns the handle. Its funcref also lives in the innermost frame.
        val before = ThreadSnapshot.capture(source, limits)
        assertFailsWith<SnapshotStateException> { ThreadSnapshot.capture(source, limits.copy(maxFrames = 1)) }
        val middle = restore(before)
        try {
            assertContentEquals(before, ThreadSnapshot.capture(middle, limits))
            for (group in listOf(source, middle)) assertEquals(emptyList(), group.drive("bind"))
            // Now a third member owns the handle and the argument supplied to the suspended import.
            val bytes = ThreadSnapshot.capture(source, limits)
            assertContentEquals(bytes, ThreadSnapshot.capture(middle, limits))
            if (incoming != null) assertContentEquals(bytes, incoming)
            val target = restore(incoming ?: bytes)
            try {
                assertContentEquals(bytes, ThreadSnapshot.capture(target, limits))
                for (group in listOf(source, middle, target)) {
                    assertEquals(listOf(Value.I32(42)), group.drive("run"))
                    assertEquals(60L, group.store.fuel)
                    assertNull(group.store.compiledStats())
                }
                assertContentEquals(ThreadSnapshot.capture(source), ThreadSnapshot.capture(target))
                for (name in listOf("bind", "run")) {
                    val trap = assertFailsWith<WasmTrap> { target.drive(name) }
                    assertEquals(TrapKind.CONTINUATION_CONSUMED, trap.kind)
                    assertEquals(if (name == "bind") 3 else 1, trap.guestStack.first().instructionIndex)
                }
                if (incoming != null) println("kwasm segment snapshot: restored external bytes")
                return bytes
            } finally {
                target.close()
            }
        } finally {
            middle.close()
        }
    } finally {
        source.close()
    }
}

class ContinuationGraphTransferTest {
    @Test
    fun twoSuspendedFramesAndAThirdOwner(): Unit = runBlocking {
        for (quantum in listOf(1, 16_384)) verifySegmentTransfer(null, quantum)
    }
}
