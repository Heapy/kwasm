package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ArrayObject
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class NumericArraySnapshotTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (type (array (mut i8)))
          (type (array (mut i16)))
          (type (array (mut i32)))
          (type (array (mut i64)))
          (type (array (mut f32)))
          (type (array (mut f64)))
          (import "host" "park" (func))
          (global (ref 0) (array.new_fixed 0 3 (i32.const -1) (i32.const 256) (i32.const 511)))
          (global (ref 1) (array.new 1 (i32.const 0x180fe) (i32.const 2)))
          (global (ref 2) (array.new_default 2 (i32.const 65536)))
          (global (ref 3) (array.new 3 (i64.const -2) (i32.const 1)))
          (global (ref 4) (array.new 4 (f32.const -0) (i32.const 1)))
          (global (ref 5) (array.new 5 (f64.const 1.5) (i32.const 1)))
          (global (ref 2) (array.new_default 2 (i32.const 0)))
          (global (mut anyref) (ref.null any))
          (func (export "save") (result i32)
            (global.set 7 (global.get 2))
            (array.fill 2 (global.get 2) (i32.const 1) (i32.const 0x12345678) (i32.const 65535))
            (array.set 1 (global.get 1) (i32.const 1) (i32.const -1))
            (call 0)
            (i32.add
              (array.get_s 0 (global.get 0) (i32.const 0))
              (array.get_u 1 (global.get 1) (i32.const 1)))))
    """.trimIndent()))

    private fun store() = Store(StoreConfig(canonicalizeNaNs = true))
    private fun imports(park: Boolean) = ResolvedImports(functions = listOf(HostImport(module.functionType(0)) {
        if (park) awaitCancellation()
        emptyList()
    }))

    private suspend fun capture(): ByteArray = withTimeout(30_000L) {
        val source = Instance(store(), module, imports(true))
        val job = async { source.invoke("save") }
        try {
            source.store.awaitSnapshotCapturable()
            val bytes = KwasmSnapshot.capture(source)
            val dst = ByteArray(bytes.size + 10) { 0x42 }
            assertEquals(bytes.size, KwasmSnapshot.captureInto(source, dst, 5))
            assertContentEquals(bytes, dst.copyOfRange(5, dst.size - 5))
            assertEquals(0x42, dst.first().toInt())
            assertEquals(0x42, dst.last().toInt())
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.capture(source, limits = SnapshotLimits(maxHeapValues = 65536))
            }
            bytes
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun untaggedLittleEndianDataRoundTripsWithoutDuplicatingAliases(): Unit = runBlocking {
        val encoded = capture()
        val graph = sectionPayloadOffset(encoded, 9)
        val start = graph + 4 + 7 * 12
        assertEquals(3 + 4 + 65536 * 4 + 8 + 4 + 8, encoded.size - start)
        assertContentEquals(
            byteArrayOf(-1, 0, -1, -2, -128, -1, -1, 0, 0, 0, 0, 0x78, 0x56, 0x34, 0x12),
            encoded.copyOfRange(start, start + 15),
        )
        val target = KwasmSnapshot.restore(encoded, module, store(), imports(false))
        assertEquals(0, target.store.gcHeapStats().allocatedObjects)
        assertEquals(7, target.store.gcHeapStats().arrays)
        fun array(index: Int) = (target.globals[index].value as Value.Ref.Gc).value as ArrayObject
        assertSame(array(2), array(7))
        for (i in 0..6) assertTrue(array(i).elements.isNumeric)
        assertEquals(Value.I32(0x12345678), array(2).elements.last())
        assertEquals(Value.I64(-2), array(3).elements.single())
        assertEquals(Value.F32(-0f), array(4).elements.single())
        assertEquals(Value.F64(1.5), array(5).elements.single())
        assertTrue(array(6).elements.isEmpty())
        assertContentEquals(encoded, KwasmSnapshot.capture(target))
        assertEquals(listOf(Value.I32(65534)), target.resume())
    }

    @Test
    fun rejectWrongTypeCountVersionAndMissingPayloadBeforeInstalling(): Unit = runBlocking {
        val encoded = capture()
        val graph = sectionPayloadOffset(encoded, 9)
        val target = Instance(store(), module, imports(false))
        val before = target.globals.map { it.value }
        fun invalid(index: Int, byte: Int) {
            val changed = encoded.copyOf().apply { this[index] = byte.toByte() }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(changed, target) }
            assertEquals(before, target.globals.map { it.value })
        }
        invalid(8, 2) // old format
        invalid(graph + 4, 0) // array declared as struct
        invalid(graph + 8, 99) // no array at this type index
        invalid(graph + 12, 4) // payload one byte too short
        invalid(graph + 12, 2) // trailing data
        invalid(graph + 15, 127) // extreme declared length
        assertFailsWith<SnapshotFormatException> {
            KwasmSnapshot.restore(encoded, target, limits = SnapshotLimits(maxHeapValues = 65536))
        }
        assertEquals(before, target.globals.map { it.value })
    }
}
