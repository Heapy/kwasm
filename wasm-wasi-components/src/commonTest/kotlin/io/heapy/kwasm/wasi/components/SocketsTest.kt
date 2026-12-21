package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import kotlinx.coroutines.*
import kotlin.test.*

class SocketsTest {
    private fun sockets(policy: WasiNetwork? = WasiNetwork()) = Sockets(Host(WasiComponents(network = policy)))

    private fun failure(code: String, e: NetworkError) = assertEquals(code, e.code)

    @Test
    fun importsDoNotGrantAccessAndTheResolverIsExplicit() = runBlocking {
        val b = WasiBindings().also { Host(WasiComponents()).preview3(it) }
        assertEquals(41, b.interfaces.filterKeys { it.startsWith("wasi:sockets/") }.values.sumOf { it.size })
        val denied = err(ComponentVariant("access-denied"))
        for (proto in listOf("tcp", "udp")) {
            val create = b.member("sockets/types", "[static]$proto-socket.create", "0.3.3")
            assertEquals(denied, create.call(listOf("ipv4")))
        }
        val lookup = b.member("sockets/ip-name-lookup", "resolve-addresses", "0.3.3")
        assertEquals(denied, lookup.call(listOf("localhost")))
        val names = mutableListOf<String>()
        val network = WasiNetwork(lookup = {
            names.add(it)
            if (it == "xn--bcher-kva.example") listOf(WasiAddress.localhost(0)) else emptyList()
        })
        val v4 = ComponentVariant("ipv4", listOf(127, 0, 0, 1))
        assertEquals(listOf(v4), network.resolve("127.0.0.1"))
        assertEquals(listOf(v4), network.resolve("::ffff:127.0.0.1"))
        assertEquals("ipv6", network.resolve("::1").single().case)
        failure("invalid-argument", assertFailsWith { network.resolve("::abcd::") })
        failure("invalid-argument", assertFailsWith { network.resolve("a..b") })
        assertTrue(names.isEmpty())
        assertEquals(listOf(v4), network.resolve("Bücher.example."))
        assertEquals(listOf("xn--bcher-kva.example"), names)
        failure("name-unresolvable", assertFailsWith { network.resolve("missing.example") })
        val slow = WasiNetwork(timeoutMillis = 5, lookup = { awaitCancellation() })
        failure("temporary-resolver-failure", assertFailsWith { slow.resolve("slow.example") })
    }

    @Test
    fun policyLimitsAndDroppedSocketsReleaseEverySlot() = runBlocking {
        val sockets = sockets(WasiNetwork(maxSockets = 1, allow = { use, _ -> use != SocketUse.TcpConnect }))
        sockets.create(true, false).drop()
        val tcp = sockets.create(true, false)
        failure("out-of-memory", assertFailsWith { sockets.create(false, true) })
        failure("access-denied", assertFailsWith { tcp.connect(WasiAddress.localhost(80)) })
        tcp.drop()
        val udp = sockets.create(false, false)
        val addr = WasiAddress.localhost(0)
        udp.bind(addr)
        failure("access-denied", assertFailsWith { udp.sendTo(byteArrayOf(1), WasiAddress(listOf(192, 0, 2, 1), 80)) })
        val port = udp.local
        udp.drop()
        udp.drop()
        sockets.create(false, false).also { it.bind(port) }.drop()
        assertEquals(0, sockets.count)
    }

    @Test
    fun cancelledReceivePreservesTheNextDatagramAndTimeoutKeepsTheSocketUsable() = runBlocking {
        for (v6 in listOf(false, true)) {
            val set = sockets(WasiNetwork(timeoutMillis = 50))
            val receiver = set.create(false, v6)
            val client = set.create(false, v6)
            receiver.bind(WasiAddress.localhost(0, v6))
            failure("timeout", assertFailsWith { receiver.packet() })
            client.connect(receiver.local)
            receiver.connect(client.local)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { receiver.packet() }
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            client.sendTo(byteArrayOf(42), null)
            val packet = receiver.packet()
            assertContentEquals(byteArrayOf(42), packet.first() as ByteArray)
            assertEquals(client.local.variant(), packet.last())
            client.sendTo(ByteArray(0), null)
            assertEquals(0, (receiver.packet().first() as ByteArray).size)
            client.disconnect()
            client.drop()
            receiver.drop()
            assertEquals(0, set.count)
        }
    }

    @Test
    fun streamsAndCompletionKeepTheirOwnSocketReference() = runBlocking {
        withTimeout(5000) {
            for (v6 in listOf(false, true)) {
                val set = sockets()
                val server = set.create(true, v6)
                server.bind(WasiAddress.localhost(0, v6))
                val address = server.local
                val incoming = server.listen()
                server.drop()
                val client = set.create(true, v6)
                client.connect(address)
                val peer = incoming.read(1)!!.single() as Sockets.Socket
                incoming.drop()
                val (data, done) = peer.receive()
                val stream = data as ComponentStream
                val status = done as ComponentFuture
                peer.drop()
                val source = object : ComponentStream {
                    var sent = false
                    override suspend fun read(maxElements: Int) = if (sent) null else listOf(1, 2, 3).also { sent = true }
                }
                val sent = client.send(source)
                client.drop()
                assertEquals(ok(), sent.await())
                assertEquals(listOf<Any?>(1), stream.read(1))
                val rest = mutableListOf<Any?>()
                stream.consume(64) { rest.addAll(it) }
                assertEquals(listOf<Any?>(2, 3), rest)
                assertEquals(ok(), status.await())
                stream.drop()
                assertEquals(2, set.count)
                sent.drop()
                status.drop()
                assertEquals(0, set.count)
                set.create(true, v6).also { it.bind(address) }.drop()
                assertEquals(0, set.count)
            }
        }
    }
}
