package io.heapy.kwasm.component

import io.heapy.kwasm.*
import kotlinx.coroutines.*
import kotlin.test.*

class SchedulerTest {
    private suspend fun work(block: suspend (Int) -> Int) = ComponentLinker()
        .defineFunction("work", "async (x:u32)->u32") { block(it.single() as Int) }
        .instantiate(Component.decode(fixture("async-host")))

    @Test
    fun immediateAndDeferredCallsInBothAbis() = runBlocking {
        withTimeout(5_000) {
            val i = work { n ->
                if (n > 0) delay(2)
                n + 1
            }
            for (method in listOf("invoke", "sync")) {
                assertEquals(1, i.call(method, arguments = listOf(0)))
                assertEquals(42, i.call(method, arguments = listOf(41)))
            }
            assertEquals(42, i.call("early"))
            assertFailsWith<ComponentTrap> { i.call("underflow") }
            assertFailsWith<ComponentTrap> { i.call("excess") }
            i.close()
            i.store.cancel()
        }
    }

    @Test
    fun cancellationAcknowledgesExactlyOneSubtaskAndOneCallback() = runBlocking {
        withTimeout(5_000) {
            var cancelled = 0
            val i = work {
                try {
                    awaitCancellation()
                } finally {
                    cancelled++
                }
            }
            assertEquals(4, i.call("stop", arguments = listOf(7)))
            assertEquals(1, cancelled)
            assertFalse(i.requestCancellation())
            val task = async { runCatching { i.call("cancel") }.exceptionOrNull() }
            while (!i.requestCancellation()) yield()
            assertFalse(i.requestCancellation())
            assertIs<ComponentCancelled>(task.await())
            assertFalse(i.store.poisoned)
            i.close()
            i.store.cancel()
        }
    }

    @Test
    fun hostFuturesAndSuspendedImportsShareACapacityBound() = runBlocking {
        val module = Component.decode(fixture("threads"), ComponentLimits(maxTasks = 1))
        val instance = ComponentLinker().instantiate(module)
        try {
            instance.runtime.execute {
                val release = CompletableDeferred<Unit>()
                val first = componentFuture { release.await() }
                assertFailsWith<ComponentTrap> { componentFuture { Unit } }
                assertFailsWith<ComponentTrap> { instance.runtime.scheduler.hostCall({ Unit }) {} }
                release.complete(Unit)
                first.await()
                assertEquals(42, componentFuture { 42 }.await())
                val cancelled = componentFuture { awaitCancellation() }
                cancelled.drop()
                assertFailsWith<CancellationException> { cancelled.await() }
                assertEquals(43, componentFuture { 43 }.await())
            }
        } finally {
            instance.close()
            instance.store.cancel()
        }
    }

    @Test
    fun rejectedAsyncImportLeavesItsOwnArgumentWithTheCaller() = runBlocking {
        for (limit in 1..2) {
            var drops = 0
            var consumed = 0
            val module = Component.decode(fixture("async-resource"), ComponentLimits(maxTasks = limit))
            val instance = ComponentLinker().defineType("token", "token")
                .defineFunction("issue", "()->own(token)") {
                    componentFuture { awaitCancellation() }
                    object : ComponentResource {
                        override suspend fun drop() { drops++ }
                    }
                }
                .defineFunction("consume", "async (value:own(token))->_") {
                    consumed++
                    (it.single() as ComponentResource).drop()
                }
                .instantiate(module)
            try {
                if (limit == 1) {
                    val failure = assertFailsWith<ComponentTrap> { instance.call("run") }
                    assertContains(failure.message.orEmpty(), "host operations")
                    assertEquals(0, consumed)
                } else {
                    assertEquals(2, instance.call("run"))
                    assertEquals(1, consumed)
                }
            } finally {
                instance.close()
                instance.store.cancel()
            }
            assertEquals(1, drops)
        }
    }

    @Test
    fun aSynchronousCallerCanCancelABackpressuredTaskOrAReadyCallback() = runBlocking {
        val instance = ComponentLinker().instantiate(Component.decode(fixture("cancel-child")))
        try {
            assertEquals(4, instance.call("run", arguments = listOf(false)))
            assertEquals(3, instance.call("run", arguments = listOf(true)))
            assertTrue(instance.runtime.scheduler.threads.isEmpty())
        } finally {
            instance.close()
            instance.store.cancel()
        }
    }

    @Test
    fun threadsShareFuelButNotContextAndResumeInOrder() = runBlocking {
        val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 1000))
        val i = ComponentLinker().instantiate(Component.decode(fixture("threads")), store)
        assertEquals(42, i.call("run", arguments = listOf(0)))
        val after = store.fuel
        assertTrue(after in 1..949, "remaining fuel $after")
        assertEquals(42, i.call("run", arguments = listOf(0)))
        assertEquals(2 * after - 1000, store.fuel)
        assertFailsWith<ComponentTrap> { i.call("run", arguments = listOf(1)) }
        assertFailsWith<ComponentTrap> { i.call("blocked") }
        i.close()
        store.cancel()
    }

    @Test
    fun oneStoreCannotBeEnteredFromAParkedHostOperation() = runBlocking {
        withTimeout(5000) {
            val parked = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val i = work { n ->
                parked.complete(Unit)
                resume.await()
                n
            }
            val first = async { i.call("sync", arguments = listOf(82)) }
            parked.await()
            assertFailsWith<IllegalStateException> { i.call("sync", arguments = listOf(99)) }
            resume.complete(Unit)
            assertEquals(82, first.await())
            i.close()
            i.store.cancel()
        }
    }
}
