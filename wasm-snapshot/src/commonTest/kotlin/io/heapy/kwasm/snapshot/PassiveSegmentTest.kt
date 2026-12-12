package io.heapy.kwasm.snapshot

import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class PassiveSegmentTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (type ${'$'}box (struct (field (mut i32))))
          (type ${'$'}other (struct (field i32)))
          (type ${'$'}array (array (mut (ref null ${'$'}box))))
          (import "host" "park" (func ${'$'}park))
          (table 1 (ref null ${'$'}box))
          (elem ${'$'}segment (ref null ${'$'}box) (struct.new ${'$'}box (i32.const 5)))
          (func ${'$'}read (export "read") (result i32)
            (table.init ${'$'}segment (i32.const 0) (i32.const 0) (i32.const 1))
            (struct.get ${'$'}box 0 (table.get (i32.const 0))))
          (func (export "update") (result i32)
            (local ${'$'}a (ref null ${'$'}array))
            (drop (call ${'$'}read))
            (struct.set ${'$'}box 0 (table.get (i32.const 0)) (i32.const 41))
            (local.set ${'$'}a (array.new_elem ${'$'}array ${'$'}segment (i32.const 0) (i32.const 1)))
            (struct.set ${'$'}box 0 (array.get ${'$'}array (local.get ${'$'}a) (i32.const 0))
              (i32.add (struct.get ${'$'}box 0 (array.get ${'$'}array (local.get ${'$'}a) (i32.const 0))) (i32.const 1)))
            (array.init_elem ${'$'}array ${'$'}segment (local.get ${'$'}a) (i32.const 0) (i32.const 0) (i32.const 1))
            (i32.add (struct.get ${'$'}box 0 (array.get ${'$'}array (local.get ${'$'}a) (i32.const 0))) (call ${'$'}read)))
          (func (export "continue") (result i32)
            (drop (call ${'$'}read))
            (struct.set ${'$'}box 0 (table.get (i32.const 0)) (i32.const 91))
            (table.set (i32.const 0) (ref.null ${'$'}box))
            (call ${'$'}park)
            (call ${'$'}read))
          (func (export "drop")
            (elem.drop ${'$'}segment)
            (elem.drop ${'$'}segment))
          (func (export "clear")
            (elem.drop ${'$'}segment)
            (call ${'$'}park)))
    """.trimIndent()))

    private fun store() = Store(StoreConfig(canonicalizeNaNs = true))

    private fun imports(park: Boolean = false) = ResolvedImports(
        functions = listOf(HostImport(FuncType(emptyList(), emptyList())) {
            if (park) awaitCancellation()
            emptyList()
        }),
    )

    @Test
    fun tableAndArrayInitializersShareTheOriginalValueOnlyWithinTheInstance(): Unit = runBlocking {
        val first = Instance(store(), module, imports())
        val second = Instance(store(), module, imports())
        assertEquals(listOf(Value.I32(84)), first.invoke("update"))
        assertEquals(listOf(Value.I32(42)), first.invoke("read"))
        assertEquals(listOf(Value.I32(5)), second.invoke("read"))
        first.invoke("drop")
        assertEquals(TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS, assertFailsWith<WasmTrap> { first.invoke("read") }.kind)
        assertEquals(listOf(Value.I32(5)), second.invoke("read"))
    }

    private suspend fun capture(
        action: String,
        limits: SnapshotLimits = SnapshotLimits(),
        module: Module = this.module,
    ): ByteArray = withTimeout(30_000L) {
        val instance = Instance(store(), module, imports(park = true))
        coroutineScope {
            val invocation = async { instance.invoke(action) }
            try {
                instance.store.awaitSnapshotCapturable()
                KwasmSnapshot.capture(instance, limits = limits)
            } finally {
                invocation.cancelAndJoin()
            }
        }
    }

    @Test
    fun mutableObjectReachableOnlyFromAnElementSegmentSurvivesRestore(): Unit = runBlocking {
        val bytes = capture("continue")
        val fresh = KwasmSnapshot.restore(bytes, module, store(), imports())
        assertContentEquals(bytes, KwasmSnapshot.capture(fresh))
        assertEquals(listOf(Value.I32(91)), fresh.resume())

        val existing = Instance(store(), module, imports())
        existing.invoke("drop")
        KwasmSnapshot.restore(bytes, existing)
        assertEquals(listOf(Value.I32(91)), existing.resume())
        assertEquals(listOf(Value.I32(91)), existing.invoke("read"))
    }

    @Test
    fun malformedElementPayloadsAreRejectedBeforeTheTargetChanges(): Unit = runBlocking {
        val bytes = capture("continue")
        val target = Instance(store(), module, imports())
        assertEquals(listOf(Value.I32(84)), target.invoke("update"))
        // One dropped bit follows the count, then zero data segments and one live segment.
        val section = sectionPayloadOffset(bytes, 8)
        val count = section + 4 + 1 + 4
        val slot = count + 12
        assertEquals(9, bytes[slot].toInt()) // GC reference
        assertEquals(4, bytes[11].toInt() and 4) // feature bit 10
        val corrupt = listOf(
            bytes.copyOf().apply { this[11] = (this[11].toInt() and 0xfb).toByte() },
            bytes.copyOf().apply { this[section + 4] = 1 },
            bytes.copyOf().apply { this[count] = 0 },
            bytes.copyOf().apply { this[count + 4] = 1 },
            bytes.copyOf().apply { this[count + 8] = 0 },
            bytes.copyOf().apply { this[slot] = 0 }, // i32
            bytes.copyOf().apply { this[slot + 2] = 1 }, // unknown graph id
        )
        for (invalid in corrupt) {
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(invalid, target) }
        }
        // Change the only heap node to another well-formed struct with an immutable field.
        val typeIndex = sectionPayloadOffset(bytes, 9) + 8
        assertEquals(0, bytes[typeIndex].toInt())
        val incompatible = bytes.copyOf().apply { this[typeIndex] = 1 }
        val error = assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(incompatible, target) }
        assertContains(error.message.orEmpty(), "element segment 0 value 0")
        assertEquals(listOf(Value.I32(42)), target.invoke("read"))
    }

    @Test
    fun liveElementsRespectTheValueBudgetOnBothPaths(): Unit = runBlocking {
        val limit = SnapshotLimits(maxValues = 0)
        assertFailsWith<SnapshotStateException> { capture("continue", limit) }
        val bytes = capture("continue")
        assertFailsWith<SnapshotFormatException> {
            KwasmSnapshot.restore(bytes, module, store(), imports(), limits = limit)
        }
        val dropped = capture("clear", limit)
        assertEquals(0, dropped[11].toInt() and 4)
        assertEquals(emptyList(), KwasmSnapshot.restore(dropped, module, store(), imports(), limits = limit).resume())
    }

    @Test
    fun staticFunctionSegmentsKeepTheCompactFormatAndCanBeRestoredAfterDrop(): Unit = runBlocking {
        val simple = Module.decode(WatComposer.compose("""
            (module
              (type ${'$'}t (func (result i32)))
              (import "host" "park" (func ${'$'}park))
              (table 1 funcref)
              (elem ${'$'}segment func ${'$'}f)
              (func ${'$'}f (type ${'$'}t) i32.const 77)
              (func (export "drop") (elem.drop ${'$'}segment))
              (func (export "start") (result i32)
                (call ${'$'}park)
                (table.init ${'$'}segment (i32.const 0) (i32.const 0) (i32.const 1))
                (call_indirect (type ${'$'}t) (i32.const 0))))
        """.trimIndent()))
        val bytes = capture("start", module = simple)
        assertEquals(0, bytes[11].toInt() and 4)
        val target = Instance(store(), simple, imports())
        target.invoke("drop")
        KwasmSnapshot.restore(bytes, target)
        assertEquals(listOf(Value.I32(77)), target.resume())
    }

    @Test
    fun aDropStaysDroppedAfterRestore(): Unit = runBlocking {
        val target = KwasmSnapshot.restore(capture("clear"), module, store(), imports())
        assertEquals(emptyList(), target.resume())
        assertEquals(TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS, assertFailsWith<WasmTrap> { target.invoke("read") }.kind)
    }
}
