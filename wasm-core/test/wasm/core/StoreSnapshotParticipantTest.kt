package io.heapy.kwasm

import io.heapy.kwasm.binary.Module
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class StoreSnapshotParticipantTest {
    private var captures: Int = 0
    private var commits: Int = 0

    // Kotlin/Native can repeat a test on the same instance.
    @BeforeTest
    fun resetParticipantCounters() {
        captures = 0
        commits = 0
    }

    @Test
    fun hostStateCannotBeCapturedOutsideTheRuntimeSnapshotGate() {
        val store = Store()
        store.registerHostSnapshotParticipant(participant("test.capture"))

        val failure = assertFailsWith<SnapshotStateException> {
            store.captureHostSnapshotState(Instance(store, emptyModule(), ResolvedImports()), hooks = null)
        }

        assertFalse(failure.message.orEmpty().contains("test.capture"))
        assertEquals(0, captures)
    }

    @Test
    fun preparedRestoreIsSingleUse() {
        val store = Store()
        store.registerHostSnapshotParticipant(participant("test.single-use"))
        val restore = store.prepareHostSnapshotRestore(
            listOf(RuntimeHostSnapshot("test.single-use", byteArrayOf(1))),
            hooks = null,
        )

        restore.commit()

        assertEquals(1, commits)
        assertFailsWith<SnapshotStateException> { restore.commit() }
        assertEquals(1, commits)
    }

    @Test
    fun preparedRestoreBecomesStaleWhenStoreStateChanges() {
        val store = Store()
        store.registerHostSnapshotParticipant(participant("test.stale"))
        val restore = store.prepareHostSnapshotRestore(
            listOf(RuntimeHostSnapshot("test.stale", byteArrayOf(1))),
            hooks = null,
        )

        store.addFuel(1)

        assertFailsWith<SnapshotStateException> { restore.commit() }
        assertEquals(0, commits)
    }

    @Test
    fun directControllerChangesInvalidateAPreparedRestore() {
        val changes = listOf<(Store) -> Unit>(
            { it.controller.addFuel(1) },
            { it.controller.requestPause() },
            { it.controller.requestPause().resume() },
            { it.cancel() },
        )
        for (change in changes) {
            val store = Store()
            store.registerHostSnapshotParticipant(participant("test.controls"))
            val restore = store.prepareHostSnapshotRestore(
                listOf(RuntimeHostSnapshot("test.controls", byteArrayOf(1))),
                hooks = null,
            )
            change(store)
            assertFailsWith<SnapshotStateException> { restore.commit() }
            assertEquals(0, commits)
            assertEquals(StoreStatus.Idle, store.status.value)
        }
    }

    @Test
    fun resumingAnExistingPauseInvalidatesAPreparedRestore() {
        val store = Store()
        val handle = store.requestPause()
        store.registerHostSnapshotParticipant(participant("test.resume"))
        val restore = store.prepareHostSnapshotRestore(
            listOf(RuntimeHostSnapshot("test.resume", byteArrayOf(1))),
            hooks = null,
        )
        handle.resume()
        assertFailsWith<SnapshotStateException> { restore.commit() }
        assertEquals(0, commits)
    }

    @Test
    fun aPreparedRestoreIsConsumedBeforeItsFirstCallback() {
        val store = Store()
        lateinit var restore: HostSnapshotRestore
        store.registerHostSnapshotParticipant(participant("test.reentry") {
            if (++commits == 1) assertFailsWith<SnapshotStateException> { restore.commit() }
        })
        restore = store.prepareHostSnapshotRestore(
            listOf(RuntimeHostSnapshot("test.reentry", byteArrayOf(1))),
            hooks = null,
        )
        restore.commit()
        assertEquals(1, commits)
        assertFalse(store.poisoned)
    }

    @Test
    fun aThrowingCommitCannotBeRetriedOrLeaveOlderRestoresUsable() {
        val store = Store()
        store.registerHostSnapshotParticipant(participant("test.failure") {
            commits++
            error("participant failed")
        })
        val snapshots = listOf(RuntimeHostSnapshot("test.failure", byteArrayOf(1)))
        val first = store.prepareHostSnapshotRestore(snapshots, hooks = null)
        val second = store.prepareHostSnapshotRestore(snapshots, hooks = null)
        assertFailsWith<IllegalStateException> { first.commit() }
        assertEquals(StoreStatus.Poisoned, store.status.value)
        assertFailsWith<SnapshotStateException> { first.commit() }
        assertFailsWith<SnapshotStateException> { second.commit() }
        assertEquals(1, commits)
    }

    @Test
    fun closedStoreRefusesNewAndPreparedHostRestores() {
        val store = Store()
        store.registerHostSnapshotParticipant(participant("test.closed"))
        val snapshots = listOf(RuntimeHostSnapshot("test.closed", byteArrayOf(1)))
        val prepared = store.prepareHostSnapshotRestore(snapshots, hooks = null)
        store.cancel()
        assertFailsWith<SnapshotStateException> { prepared.commit() }
        assertFailsWith<SnapshotStateException> { store.prepareHostSnapshotRestore(snapshots, hooks = null) }
        assertEquals(0, commits)
    }

    @Test
    fun cancellingDuringCommitStopsLaterHostCallbacks() {
        val store = Store()
        val calls = mutableListOf<String>()
        val ids = listOf("test.first", "test.second")
        for (id in ids) {
            store.registerHostSnapshotParticipant(participant(id) {
                calls += id
                store.cancel()
            })
        }
        val snapshots = ids.map { RuntimeHostSnapshot(it, byteArrayOf(1)) }
        val prepared = store.prepareHostSnapshotRestore(snapshots, hooks = null)
        assertFailsWith<SnapshotStateException> { prepared.commit() }
        assertEquals(listOf(ids.first()), calls)
        assertEquals(StoreStatus.Poisoned, store.status.value)
    }

    @Test
    fun equalParticipantIdsAreIsolatedByInstance() {
        val store = Store()
        val module = emptyModule()
        val first = Instance(store, module, ResolvedImports())
        val second = Instance(store, module, ResolvedImports())
        val firstParticipant = scopedParticipant("test.scoped")
        val secondParticipant = scopedParticipant("test.scoped")

        store.registerHostSnapshotParticipant(first, firstParticipant)
        store.registerHostSnapshotParticipant(second, secondParticipant)

        assertSame(
            firstParticipant,
            store.hostSnapshotParticipant("test.scoped", first),
        )
        assertSame(
            secondParticipant,
            store.hostSnapshotParticipant("test.scoped", second),
        )
        assertNull(store.hostSnapshotParticipant("test.scoped"))
    }

    @Test
    fun conflictsBetweenStoreAndInstanceScopesFailAtRegistrationInEitherOrder() {
        for (globalFirst in listOf(false, true)) {
            val store = Store()
            val guest = Instance(store, emptyModule(), ResolvedImports())
            val shared = participant("test.owner")
            val local = scopedParticipant(shared.id)
            if (globalFirst) {
                store.registerHostSnapshotParticipant(shared)
                assertFailsWith<SnapshotStateException> { store.registerHostSnapshotParticipant(guest, local) }
                assertSame(shared, store.hostSnapshotParticipant(shared.id, guest))
            } else {
                store.registerHostSnapshotParticipant(guest, local)
                assertFailsWith<SnapshotStateException> { store.registerHostSnapshotParticipant(shared) }
                assertSame(local, store.hostSnapshotParticipant(shared.id, guest))
                assertNull(store.hostSnapshotParticipant(shared.id))
            }
        }
    }

    private fun emptyModule(): Module =
        Module.decode(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))

    private fun participant(
        id: String,
        commit: () -> Unit = { commits++ },
    ): HostSnapshotParticipant =
        object : HostSnapshotParticipant {
            override val id: String = id

            override fun capture(hooks: HostSnapshotHooks?): ByteArray {
                captures++
                return byteArrayOf(1)
            }

            override fun prepareRestore(
                payload: ByteArray,
                hooks: HostSnapshotHooks?,
            ): HostSnapshotRestore {
                assertEquals(listOf(1.toByte()), payload.toList())
                return HostSnapshotRestore { commit() }
            }
        }

    private fun scopedParticipant(id: String): InstanceScopedHostSnapshotParticipant =
        object : InstanceScopedHostSnapshotParticipant {
            override val id: String = id

            override fun capture(
                instance: Instance,
                hooks: HostSnapshotHooks?,
            ): ByteArray = ByteArray(0)

            override fun prepareRestore(
                payload: ByteArray,
                target: HostRestoreTarget,
                hooks: HostSnapshotHooks?,
            ): HostSnapshotRestore = HostSnapshotRestore {}
        }
}
