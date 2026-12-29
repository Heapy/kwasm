@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.fixtures.Optimized
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

class CacheConcurrencyTest {
    private val registry = Optimized.artifact
    private val leaf = registry.regions.single { it.layout.function == index("leaf") }
    private val key = CodeKey(registry.id, leaf.layout.function, leaf.layout.root)
    private val cache = SharedCodeCache(64, maxEntries = 1, timeout = 30.seconds)

    @Test
    fun clearingAnActiveBuildDoesNotPublishOverItsReplacement(): Unit = runBlocking {
        val begun = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val discarded = AtomicInt(0)
        val late = async(Dispatchers.Default) {
            cache.getOrCompile(key) {
                begun.complete(Unit)
                runBlocking { withTimeout(30_000L) { publish.await() } }
                GeneratedCode(leaf, 64) { check(discarded.fetchAndAdd(1) == 0) }
            }
        }
        try {
            withTimeout(30_000L) { begun.await() }
            assertNull(cache.getOrCompile(key) { error("concurrent build") })
            cache.clear()
            val replacement = assertNotNull(cache.getOrCompile(key) { GeneratedCode(leaf, 32) })
            publish.complete(Unit)
            assertNull(late.await())
            assertEquals(1, discarded.load())
            assertSame(replacement, cache.getOrCompile(key) { error("lost replacement") })
            assertEquals(32, cache.bytes)
        } finally {
            publish.complete(Unit)
            cache.clear()
        }
    }

    @Test
    fun concurrentStoresHoldTheOldCodeUntilBothReturn(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val released = AtomicInt(0)
        val held = CompiledRegion(leaf.layout) { frame, block ->
            if (frame.slots[0] == 0L) {
                entered.complete(Unit)
                runBlocking { withTimeout(30_000L) { resume.await() } }
            } else {
                // Both stores are executing this handle. Admit a fresh generation for the same key.
                cache.clear()
                assertEquals(0, released.load())
                assertNotNull(cache.getOrCompile(key) { GeneratedCode(leaf, 32) })
            }
            leaf.code.run(frame, block)
        }
        val old = assertNotNull(cache.getOrCompile(key) {
            GeneratedCode(held, 64) { check(released.fetchAndAdd(1) == 0) }
        })
        suspend fun call(region: CompiledRegion, n: Int, entries: Long) {
            val guest = instance(artifact = CompiledModule(registry.id, listOf(region)))
            try {
                assertEquals(i32(n * 3), guest.invoke("leaf", i32(n)))
                assertEquals(entries, guest.store.compiledStats()!!.entries)
            } finally {
                guest.store.cancel()
            }
        }
        val active = async(Dispatchers.Default) { call(old, 0, 1) }
        try {
            withTimeout(30_000L) { entered.await() }
            call(old, 1, 1)
            assertEquals(0, released.load())
            call(old, 2, 0)
            call(assertNotNull(cache.getOrCompile(key) { error("lost replacement") }), 3, 1)
            assertEquals(0, released.load())
            resume.complete(Unit)
            active.await()
            assertEquals(1, released.load())
            assertEquals(32, cache.bytes)
        } finally {
            resume.complete(Unit)
            cache.clear()
        }
    }
}
