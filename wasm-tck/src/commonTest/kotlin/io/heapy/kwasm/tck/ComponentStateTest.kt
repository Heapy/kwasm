package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import io.heapy.kwasm.wasi.components.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ComponentStateTest {
    private val module = Component.decode(portableComponent())

    private class State(val refuse: Boolean) : HostSnapshotParticipant {
        override val id = "test"
        var commits = 0
        override fun capture(hooks: HostSnapshotHooks?) = byteArrayOf(42)
        override fun prepareRestore(payload: ByteArray, hooks: HostSnapshotHooks?): HostSnapshotRestore {
            assertContentEquals(byteArrayOf(42), payload)
            if (refuse) throw SnapshotStateException("host refused")
            return HostSnapshotRestore { commits++ }
        }
    }

    @Test
    fun rejectChangedRightsAndRefusedParticipantBeforeApplyingState() = runBlocking {
        val input = ByteArrayWasiInput("read".encodeToByteArray())
        input.read(1)
        val output = BufferWasiOutput()
        output.write("saved".encodeToByteArray())
        val config = WasiConfig(standardInput = input, standardOutput = output)
        val source = WasiComponents(config).linker().registerParticipant(State(false))
            .instantiate(module, Store(StoreConfig(canonicalizeNaNs = true)))
        val bytes = source.captureSnapshot()
        source.close()
        val receiving = BufferWasiOutput()
        receiving.write("intact".encodeToByteArray())
        val targetIn = ByteArrayWasiInput("untouched".encodeToByteArray())
        val target = config.copy(standardInput = targetIn, standardOutput = receiving)
        val state = State(false)
        for (host in listOf(
            WasiComponents(target, terminals = setOf(WasiTerminal.Output)),
            WasiComponents(target.copy(limits = WasiLimits(maxTransferBytes = 2))),
            WasiComponents(target.copy(preopens = listOf(WasiPreopen(".", InMemoryFileSystem().root)))),
            WasiComponents(target, network = WasiNetwork(), servicePolicy = "loopback"),
        )) {
            assertFailsWith<SnapshotStateException> { host.linker().registerParticipant(state).restore(module, bytes) }
        }
        assertFailsWith<SnapshotStateException> {
            WasiComponents(target).linker().registerParticipant(State(true)).restore(module, bytes)
        }
        assertEquals(0, state.commits)
        assertEquals("intact", receiving.text())
        assertEquals("untouched", targetIn.unreadBytes().decodeToString())
        val restored = WasiComponents(target).linker().registerParticipant(state).restore(module, bytes)
        assertEquals(1, state.commits)
        assertEquals("saved", receiving.text())
        assertEquals("ead", targetIn.read(20).decodeToString())
        restored.close()
    }

    @Test
    fun serviceIdentityDoesNotOverrideNetworkRestrictions() = runBlocking {
        fun host(network: WasiNetwork, id: String = "test") =
            WasiComponents(network = network, servicePolicy = id).linker()
        val source = host(WasiNetwork()).instantiate(module, Store(StoreConfig(canonicalizeNaNs = true)))
        val bytes = try {
            source.captureSnapshot()
        } finally {
            source.close()
            source.store.cancel()
        }
        for (target in listOf(
            host(WasiNetwork(localOnly = false)),
            host(WasiNetwork(maxSockets = 129)),
            host(WasiNetwork(timeoutMillis = 100)),
            host(WasiNetwork(), "other"),
        )) {
            assertFailsWith<SnapshotStateException> { target.restore(module, bytes) }
        }
        val restored = host(WasiNetwork()).restore(module, bytes)
        restored.close()
        restored.store.cancel()
    }

    @Test
    fun rejectUnboundExternalState() = runBlocking {
        for (host in listOf(
            WasiComponents(WasiConfig(standardInput = WasiInput { ByteArray(0) })),
            WasiComponents(WasiConfig(preopens = listOf(WasiPreopen(".", InMemoryFileSystem().root)))),
            WasiComponents(network = WasiNetwork()),
        )) {
            val source = host.linker().instantiate(module, Store(StoreConfig(canonicalizeNaNs = true)))
            assertFailsWith<SnapshotStateException> { source.captureSnapshot() }
            source.close()
        }
    }
}
