package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.fixtures.byteMemory
import io.heapy.kwasm.fixtures.tiny.KwasmAot as ByteMemory
import io.heapy.kwasm.fixtures.staticBytes
import io.heapy.kwasm.generated.KwasmAot
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class StaticCompilerTest {
    private val module = Module.decode(staticBytes)
    private fun store() = Store(StoreConfig(canonicalizeNaNs = true))
    private fun image(instance: Instance) = KwasmSnapshot.captureIntegerImage(
        instance, IntArray(instance.memories.size), IntArray(instance.globals.size),
    )

    @Test
    fun staticGlobalsAndUnalignedMemoryRestoreInTheOrdinaryVM(): Unit = runBlocking {
        val code = KwasmAot()
        val instance = Instance.instantiate(store(), module)
        val initial = code.snapshot()
        assertEquals(module.encodedSha256().toHexString(), KwasmAot.moduleSha256)
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(instance) }
        assertContentEquals(image(instance), initial)
        assertEquals(0x01000003, code.function1())
        for (value in listOf(0L, -2L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0123456789abcdefL)) {
            val result = instance.invoke("advance", listOf(Value.I64(value)))
            assertEquals(result, listOf(Value.I64(code.function0(value))))
            assertEquals(instance.invoke("read"), i32(code.invoke("read").single().toInt()))
            assertContentEquals(image(instance), code.snapshot())
        }
        assertContentEquals(initial, KwasmAot().snapshot())
        val copy = KwasmSnapshot.restore(code.snapshot(), module, store())
        assertEquals(instance.invoke("advance", listOf(Value.I64(33))), copy.invoke("advance", listOf(Value.I64(33))))
        assertContentEquals(instance.memories[0].borrowBytes(), copy.memories[0].borrowBytes())
        assertEquals(copy.globals[0].value, Value.I64(code.invoke("advance", 33).single()))
        val detached = code.snapshot()
        detached.fill(0)
        assertContentEquals(image(copy), code.snapshot())
        assertFailsWith<IllegalStateException> { code.invoke("missing") }
        assertFailsWith<IllegalArgumentException> { code.invoke("advance") }
        copy.store.cancel()
        instance.store.cancel()
    }

    @Test
    fun bytePagesUseTheExactMemoryExtentInTheStaticImage(): Unit = runBlocking {
        val tiny = Module.decode(byteMemory, features = ModuleFeatures(customPageSizes = true))
        val code = ByteMemory()
        val instance = Instance.instantiate(store(), tiny)
        try {
            for (value in listOf(Long.MIN_VALUE, -1L, 3L)) {
                assertEquals(instance.invoke("exchange", listOf(Value.I64(value))), i32(code.function0(value)))
                assertContentEquals(image(instance), code.snapshot())
            }
            val copy = KwasmSnapshot.restore(code.snapshot(), tiny, store())
            try {
                assertEquals(9L, copy.memories.single().byteSize)
                assertEquals(copy.invoke("exchange", listOf(Value.I64(1))), i32(code.function0(1)))
                assertContentEquals(image(copy), code.snapshot())
            } finally {
                copy.store.cancel()
            }
        } finally {
            instance.store.cancel()
        }
    }

    @Test
    fun staticAccessProofCannotRunIntoTheNextImageSection() {
        fun compile(bytes: Int, body: String): StaticCompilation {
            val guest = WatComposer.compose("(module (memory $bytes (pagesize 1)) (func $body))")
            return Module.decode(guest, features = ModuleFeatures(customPageSizes = true)).compileStatic()
        }
        for (access in listOf(
            "i32.const 1 i32.load8_u drop",
            "i32.const 0 i32.load16_u drop",
            "i32.const 0 i32.const 0 i32.store8 offset=1",
            "i32.const -1 i32.const 0 i32.store8 offset=1",
        )) {
            val result = compile(1, access)
            assertTrue(result.sources.isEmpty())
            assertContains(result.uncovered.single(), "unproven memory access")
        }
        assertTrue(compile(1, "i32.const 0 i32.const 4 i32.store8").sources.isNotEmpty())
        assertTrue(compile(65536, "i32.const 65535 i32.load8_u drop").sources.isNotEmpty())
        assertContains(compile(65537, "").uncovered.single(), "64 KiB")
    }

    @Test
    fun strictCompilationListsEveryExitAndNeverExecutesAStartFunction() {
        val bytes = WatComposer.compose("""
            (module (import "env" "host" (func))
              (memory 1)
              (func unreachable) (start 1)
              (func call 0)
              (func (param i32) (result i32) local.get 0 i32.load)
              (func (result i32) i32.const 65535 i32.load)
              (func (param i32) (result i32) i32.const 1 local.get 0 i32.div_s))
        """)
        val declined = Module.decode(bytes).compileStatic()
        assertTrue(declined.sources.isEmpty())
        val list = declined.uncovered.joinToString()
        assertTrue("import 0" in list && "start function 1" in list)
        for (i in 1..5) assertTrue("function $i" in list, list)
        assertTrue(module.compileStatic(0).uncovered.all { "Budget" in it })
        val invalid = WatComposer.compose("""(module (memory 1) (data (i32.const 65535) "bad"))""")
        val refusal = Module.decode(invalid).compileStatic()
        assertTrue(refusal.sources.isEmpty())
        assertContains(refusal.uncovered.single(), "initialization")
    }
}
