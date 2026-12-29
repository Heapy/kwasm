package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import kotlinx.coroutines.*
import kotlin.test.*

class Preview3NetworkTest {
    @Test
    fun aListenerSurvivesAnIdleWindowAndCancelledRead(): Unit = runBlocking {
        withTimeout(10_000) {
            val sockets = Host(WasiComponents(network = WasiNetwork(timeoutMillis = 5))).sockets
            val server = sockets.create(tcp = true, ipv6 = false)
            val incoming = server.listen()
            val idle = async(start = CoroutineStart.UNDISPATCHED) { incoming.read(1) }
            delay(30)
            assertFalse(idle.isCompleted)
            idle.cancelAndJoin()
            // Only the listener has a short deadline. Let the client establish a real connection.
            val outbound = Host(WasiComponents(network = WasiNetwork())).sockets
            val client = outbound.create(tcp = true, ipv6 = false)
            client.connect(server.local)
            val peer = assertNotNull(incoming.read(1)).single() as ComponentResource
            for (resource in listOf(peer, client, incoming, server)) resource.drop()
            assertEquals(0, outbound.count)
            assertEquals(0, sockets.count)
        }
    }

    @Test
    fun providerReturnsBorrowedEndpointsAndInheritsListenerSettings(): Unit = runBlocking {
        withTimeout(15_000) {
            val services = WasiComponents(network = WasiNetwork(maxSockets = 3))
            val host = Host(services)
            val bindings = services.bindings(host)
            suspend fun call(name: String, vararg args: Any?): Any? {
                val id = if (name.endsWith(".create")) "[static]$name" else "[method]$name"
                return bindings.member("sockets/types", id, "0.3.3").call(args.toList())
            }
            suspend fun value(name: String, vararg args: Any?): Any? {
                val result = call(name, *args) as ComponentVariant
                assertEquals("ok", result.case, "$name returned $result")
                return result.value
            }
            suspend fun settings(type: String, socket: ComponentResource) {
                val tcp = type == "tcp-socket"
                val hop = if (tcp) "hop-limit" else "unicast-hop-limit"
                val options = mutableMapOf<String, Any>(
                    hop to 50, "receive-buffer-size" to 16384L, "send-buffer-size" to 8192L,
                )
                if (tcp) {
                    value("$type.set-listen-backlog-size", socket, 3L)
                    options += mapOf("keep-alive-enabled" to true, "keep-alive-interval" to 15_000_000_000L,
                        "keep-alive-idle-time" to 45_000_000_000L, "keep-alive-count" to 3)
                }
                for ((key, requested) in options) {
                    val status = call("$type.set-$key", socket, requested)
                    val current = value("$type.get-$key", socket)
                    if (status != err(ComponentVariant("not-supported"))) {
                        assertEquals(ok(), status)
                        assertEquals(requested, current)
                    }
                }
            }

            val local = WasiAddress.localhost(0).variant()
            val tcp = "tcp-socket"
            val listener = value("$tcp.create", "ipv4") as ComponentResource
            assertEquals("ipv4", call("$tcp.get-address-family", listener))
            assertEquals(false, call("$tcp.get-is-listening", listener))
            value("$tcp.bind", listener, local)
            settings(tcp, listener)
            val connections = value("$tcp.listen", listener) as ComponentStream
            assertEquals(true, call("$tcp.get-is-listening", listener))
            val endpoint = value("$tcp.get-local-address", listener)
            val client = value("$tcp.create", "ipv4") as ComponentResource
            value("$tcp.connect", client, endpoint)
            val peer = connections.read(1)!!.single() as ComponentResource
            assertEquals(endpoint, value("$tcp.get-remote-address", client))
            assertEquals(value("$tcp.get-local-address", client), value("$tcp.get-remote-address", peer))
            assertEquals(value("$tcp.get-keep-alive-enabled", listener), value("$tcp.get-keep-alive-enabled", peer))
            assertEquals(value("$tcp.get-hop-limit", listener), value("$tcp.get-hop-limit", peer))
            val (stream, done) = call("$tcp.receive", peer) as List<*>
            val (empty, failed) = call("$tcp.receive", peer) as List<*>
            assertNull((empty as ComponentStream).read(1))
            assertEquals(err(ComponentVariant("invalid-state")), (failed as ComponentFuture).await())
            empty.drop()
            failed.drop()
            val data = object : ComponentStream {
                private var sent = false
                override suspend fun read(maxElements: Int) = if (sent) null else listOf(42).also { sent = true }
            }
            val sent = call("$tcp.send", client, data) as ComponentFuture
            assertEquals(ok(), sent.await())
            assertEquals(listOf<Any?>(42), (stream as ComponentStream).read(2))
            assertNull(stream.read(2))
            assertEquals(ok(), (done as ComponentFuture).await())
            for (resource in listOf(stream, done, sent, peer, client, connections, listener)) resource.drop()
            assertEquals(0, host.sockets.count)

            val udp = "udp-socket"
            val sender = value("$udp.create", "ipv4") as ComponentResource
            val receiver = value("$udp.create", "ipv4") as ComponentResource
            settings(udp, sender)
            value("$udp.bind", receiver, local)
            val target = value("$udp.get-local-address", receiver)
            value("$udp.connect", sender, target)
            assertEquals("ipv4", call("$udp.get-address-family", sender))
            assertEquals(target, value("$udp.get-remote-address", sender))
            value("$udp.send", sender, byteArrayOf(123), option(null))
            val (bytes, source) = value("$udp.receive", receiver) as List<*>
            assertContentEquals(byteArrayOf(123), bytes as ByteArray)
            assertEquals(value("$udp.get-local-address", sender), source)
            value("$udp.disconnect", sender)
            assertEquals(err(ComponentVariant("invalid-state")), call("$udp.get-remote-address", sender))
            receiver.drop()
            sender.drop()
            assertEquals(0, host.sockets.count)
        }
    }
}
