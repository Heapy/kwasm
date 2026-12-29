package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationSpec
import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledLayout
import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.CompiledPoint
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compilationId
import io.heapy.kwasm.ir.scalarFlow
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

class SharedCodeCacheTest {
    private val source = """
        (module (import "env" "get" (func (result i32))) (memory 1)
          (func (export "run") (result i32) call 0 i32.const 0 i32.load i32.add))
    """.trimIndent()
    private val module = Module.decode(WatComposer.compose(source))
    private val spec = CompilationSpec()
    private val id = module.compilationId(spec)
    private val body = module.scalarFlow(1)!!.blocks.first().start.body
    private val key = CodeKey(id, 1, body)
    private val start = CompiledPoint(body, 0, "")
    private val layout = CompiledLayout(1, 0, 2, 4, true, "i", listOf(start, CompiledPoint(body, 1, "i")), listOf(start))
    private val code = CompiledCode { frame, block ->
        if (block == 0) frame.leave(0, 1) else {
            frame.slots[0] += frame.load32(0)
            frame.leave(3)
        }
    }

    private fun built(bytes: Int = 16, fn: CompiledCode = code, release: () -> Unit = {}) =
        GeneratedCode(CompiledRegion(layout, fn), bytes, release)

    private fun Store.instance(region: CompiledRegion, input: Int, addend: Int): Instance {
        val copy = Module.decode(module.encodedBytes())
        assertTrue(installCompiledModule(copy, CompiledModule(id, listOf(region))))
        val bindings = ResolvedImports(functions = listOf(HostImport(copy.functionType(0)) { listOf(Value.I32(input)) }))
        return Instance.instantiate(this, copy, bindings).also { it.snapshotMemories.single().storeI32(0, addend) }
    }

    @Test
    fun twoStoresShareOnlyCodeAndEvictionRetiresBothHandles(): Unit = runBlocking {
        var releases = 0
        val cache = SharedCodeCache(19)
        val a = Store(StoreConfig(fuelEnabled = true, initialFuel = 100))
        val b = Store(StoreConfig(fuelEnabled = true, initialFuel = 100))
        val first = a.instance(assertNotNull(cache.getOrCompile(key) { built { releases++ } }), 2, 7)
        val second = b.instance(assertNotNull(cache.getOrCompile(key) { error("duplicate build") }), 3, 10)
        assertEquals(listOf(Value.I32(9)), first.invoke("run"))
        assertEquals(listOf(Value.I32(13)), second.invoke("run"))
        for (store in listOf(a, b)) {
            val stats = assertNotNull(store.compiledStats())
            assertEquals(2L, stats.entries)
            assertEquals(1L, stats.exits)
            assertEquals(3L, stats.instructions)
            assertEquals(96L, store.fuel)
        }
        assertNotNull(cache.getOrCompile(key.copy(id = id.copy(abi = id.abi + 1))) { built() })
        assertEquals(1, releases)
        assertEquals(16, cache.bytes)
        assertEquals(listOf(Value.I32(9)), first.invoke("run"))
        assertEquals(listOf(Value.I32(13)), second.invoke("run"))
        assertEquals(2L, a.compiledStats()!!.entries)
        assertEquals(2L, b.compiledStats()!!.entries)
        cache.clear()
        assertEquals(1, releases)
    }

    @Test
    fun releaseWaitsForLastCallIncludingExceptionalUnwind(): Unit = runBlocking {
        for (fail in listOf(false, true)) {
            val cache = SharedCodeCache(16)
            var released = 0
            var depth = 0
            lateinit var handle: CompiledRegion
            handle = assertNotNull(cache.getOrCompile(key) {
                built(fn = CompiledCode { frame, block ->
                    if (++depth == 1) {
                        val result = handle.code.run(frame, block)
                        assertEquals(0, released)
                        result
                    } else {
                        cache.clear()
                        assertEquals(0, released)
                        assertEquals(CompiledCode.UNAVAILABLE, handle.code.run(frame, block))
                        if (fail) error("test failure")
                        code.run(frame, block)
                    }
                }) { released++ }
            })
            val instance = Store().instance(handle, 4, 5)
            if (fail) assertFailsWith<IllegalStateException> { instance.invoke("run") }
            else assertEquals(listOf(Value.I32(9)), instance.invoke("run"))
            assertEquals(1, released)
            assertEquals(0, cache.size)
        }
    }

    @Test
    fun clockFailureDoesNotReserveTheOnlyCompilationSlot() {
        val time = TestTimeSource()
        val clock = object : TimeSource {
            var broken = true
            override fun markNow() = if (broken) error("clock unavailable") else time.markNow()
        }
        val cache = SharedCodeCache(16, maxEntries = 1, clock = clock)
        val failure = assertFailsWith<IllegalStateException> {
            cache.getOrCompile(key) { error("should not start a build") }
        }
        assertEquals("clock unavailable", failure.message)
        assertEquals(0, cache.size)
        clock.broken = false
        var released = 0
        assertNotNull(cache.getOrCompile(key) { built { released++ } })
        assertNotNull(cache.getOrCompile(key) { error("should hit") })
        assertEquals(16, cache.bytes)
        cache.clear()
        assertEquals(1, released)
    }

    @Test
    fun refusalsTimeBudgetAndClearDuringCompilation() {
        val time = TestTimeSource()
        val cache = SharedCodeCache(20, timeout = 5.milliseconds, clock = time)
        var released = 0
        assertNull(SharedCodeCache(0).getOrCompile(key) { error("disabled") })
        assertNull(cache.getOrCompile(key) { null })
        assertFailsWith<IllegalStateException> { cache.getOrCompile(key) { error("failed") } }
        assertNull(cache.getOrCompile(key) { built(21) { released++ } })
        assertNull(cache.getOrCompile(key) {
            assertEquals(20, it.maxBytes)
            assertFalse(it.expired)
            time += 5.milliseconds
            assertTrue(it.expired)
            built { released++ }
        })
        assertNull(cache.getOrCompile(key) {
            assertNull(cache.getOrCompile(key) { error("duplicate build") })
            cache.clear()
            assertNotNull(cache.getOrCompile(key) { built { released++ } })
            built { released++ }
        })
        assertEquals(3, released)
        assertEquals(16, cache.bytes)
        cache.clear()
        assertEquals(4, released)
        assertEquals(0, cache.bytes)
    }

    @Test
    fun identityIncludesPolicyAndHostCapabilities() {
        val cache = SharedCodeCache(256)
        var count = 0
        for (other in listOf(
            id, id.copy(moduleSha256 = "another"), id.copy(abi = id.abi + 1),
            id.copy(spec = spec.copy(canonicalizeNaNs = true)), id.copy(spec = spec.copy(relaxedSimd = 1)),
            id.copy(spec = spec.copy(backend = "jit")), id.copy(spec = spec.copy(target = "linux-x64")),
            id.copy(spec = spec.copy(cpuFeatures = "neon")), id.copy(spec = spec.copy(options = "size")),
        )) {
            val entry = assertNotNull(cache.getOrCompile(key.copy(id = other)) { built() })
            assertEquals(++count, cache.size)
            val store = Store()
            assertEquals(id == other, store.installCompiledModule(module, CompiledModule(other, listOf(entry))))
        }
    }
}
