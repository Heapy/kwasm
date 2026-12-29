package io.heapy.kwasm.component

import io.heapy.kwasm.*
import kotlinx.coroutines.*
import kotlin.test.*

class SchedulerTest {
    private suspend fun work(block: suspend (Int) -> Int) = ComponentLinker()
        .defineFunction("work", "async (x:u32)->u32") { block(it.single() as Int) }
        .instantiate(Component.decode(fixture("async-host")))

    @Test
    fun onlyExplicitDrainExecutesTheCallbackAfterTaskReturn(): Unit = runBlocking {
        withTimeout(5_000) {
            val module = Component.decode(fixture("after-return"))
            val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 10_000)
            val store = Store(config)
            val source = ComponentLinker().instantiate(module, store)
            try {
                assertEquals(0, source.call("next"))
                val pending = store.fuel
                assertFailsWith<SnapshotStateException> { source.captureSnapshot() }
                assertEquals(pending, store.fuel)
                source.awaitIdle()
                val remaining = store.fuel
                assertTrue(remaining < pending)
                val image = source.captureSnapshot()
                val restored = ComponentLinker().restore(module, image, config)
                try {
                    assertContentEquals(image, restored.captureSnapshot())
                    restored.awaitIdle()
                    assertEquals(remaining, restored.store.fuel)
                    assertEquals(1, restored.call("next"))
                    assertEquals(1, source.call("next"))
                    restored.awaitIdle()
                    source.awaitIdle()
                    assertEquals(store.fuel, restored.store.fuel)
                    assertContentEquals(source.captureSnapshot(), restored.captureSnapshot())
                } finally {
                    restored.close()
                    restored.store.cancel()
                }
            } finally {
                source.close()
                store.cancel()
            }
            assertFailsWith<IllegalStateException> { source.awaitIdle() }
        }
    }

    @Test
    fun immediateAndDeferredCallsInAllThreeAbis() = runBlocking {
        withTimeout(5_000) {
            val i = work { n ->
                if (n > 0) delay(2)
                n + 1
            }
            for (method in listOf("invoke", "sync", "stackful")) {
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
    fun aStackfulEntryCanResumeAnExclusiveSibling(): Unit = runBlocking {
        withTimeout(5_000) {
            val i = ComponentLinker().instantiate(Component.decode(fixture("stackful")))
            try {
                repeat(2) { assertEquals(42, i.call("run")) }
                for (frame in i.runtime.activations) {
                    assertNull(frame.exclusive)
                    assertTrue(frame.threads.isEmpty())
                }
            } finally {
                i.close()
                i.store.cancel()
            }
        }
    }

    @Test
    fun aPendingCancellationCannotPretendToBeAStackfulWaitEvent(): Unit = runBlocking {
        withTimeout(5_000) {
            val ready = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val i = work { n -> ready.complete(Unit); release.await(); n + 1 }
            try {
                val task = async { i.call("stackful", arguments = listOf(41)) }
                ready.await()
                assertTrue(i.requestCancellation())
                yield()
                assertFalse(task.isCompleted)
                release.complete(Unit)
                assertEquals(42, task.await())
                assertFalse(i.requestCancellation())
            } finally {
                i.close()
                i.store.cancel()
            }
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
            assertEquals(4, i.call("stop-later", arguments = listOf(7)))
            assertEquals(2, cancelled)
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
    fun sharedEverythingRequiresASeparateExecutor() {
        assertFailsWith<io.heapy.kwasm.binary.KwasmException> {
            Component.decode(fixture("thread-shared.bad"))
        }
    }

    @Test
    fun runningParentsAndQueuedChildrenShareTheGraphLimit(): Unit = runBlocking {
        for (count in 2..3) {
            val c = Component.decode(fixture("stackful"), ComponentLimits(maxTasks = count))
            val i = ComponentLinker().instantiate(c)
            try {
                if (count < 3) {
                    val failure = assertFailsWith<ComponentTrap> { i.call("run") }
                    assertContains(failure.message.orEmpty(), "task limit")
                } else assertEquals(42, i.call("run"))
            } finally {
                i.close()
                i.store.cancel()
            }
        }
    }

    @Test
    fun oneOwnerSurvivesTwoBorrowersUntilBothHostOperationsStop(): Unit = runBlocking {
        withTimeout(10_000) {
            for (action in 0..3) {
                val started = CompletableDeferred<Unit>()
                var loans = 0
                var drops = 0
                val token = object : ComponentResource {
                    override suspend fun drop() {
                        assertEquals(0, loans)
                        drops++
                    }
                }
                val host = ComponentLinker().defineType("token", "token")
                    .defineFunction("issue", "()->own(token)") { token }
                    .defineFunction("hold", "async (value:borrow(token))->_") { args ->
                        assertSame(token, args.single())
                        if (++loans == 2) started.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            loans--
                        }
                    }
                val c = Component.decode(fixture("thread-loans"), ComponentLimits(maxTasks = 3))
                val i = host.instantiate(c)
                try {
                    if (action == 1 || action == 2) {
                        val failure = assertFailsWith<ComponentTrap> { i.call("run", arguments = listOf(action)) }
                        assertContains(failure.message.orEmpty(), if (action == 1) "still lent" else "already has an owner")
                        assertEquals(2, loans)
                        assertEquals(0, drops)
                    } else {
                        val job = async { i.call("run", arguments = listOf(0)) }
                        started.await()
                        assertEquals(2, loans)
                        if (action == 0) i.store.cancel() else job.cancel()
                        assertFailsWith<CancellationException> { job.await() }
                        assertTrue(i.store.poisoned)
                        assertEquals(0, loans)
                        assertEquals(1, drops)
                    }
                } finally {
                    i.close()
                    i.store.cancel()
                }
                assertEquals(1, drops)
                assertEquals(0, i.runtime.scheduler.jobs)
                assertTrue(i.runtime.owners.isEmpty())
                assertTrue(i.runtime.activations.all { it.threads.isEmpty() })
                assertTrue(i.runtime.scheduler.lifetime.children.none())
            }
        }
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
