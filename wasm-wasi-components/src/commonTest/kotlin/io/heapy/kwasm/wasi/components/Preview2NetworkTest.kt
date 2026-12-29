package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import kotlinx.coroutines.*
import kotlin.test.*

private class P2Network(network: WasiNetwork?) {
    val host = Host(WasiComponents(network = network))
    val b = host.services.bindings(host)
    val called = mutableSetOf<String>()

    suspend fun call(name: String, vararg args: Any?): Any? {
        val iface = when (name.substringBefore('.')) {
            "tcp-socket" -> "tcp"
            "udp-socket", "incoming-datagram-stream", "outgoing-datagram-stream" -> "udp"
            "create-tcp-socket" -> "tcp-create-socket"
            "create-udp-socket" -> "udp-create-socket"
            "instance-network" -> "instance-network"
            else -> "ip-name-lookup"
        }
        val id = if ('.' in name) "[method]$name" else name
        called += "$iface#$id"
        return b.member("sockets/$iface", id).call(args.toList())
    }

    suspend fun value(name: String, vararg args: Any?): Any? {
        val result = call(name, *args) as ComponentVariant
        assertEquals("ok", result.case, "$name returned $result")
        return result.value
    }

    suspend fun poll(vararg items: ComponentResource): Any? =
        b.member("io/poll", "poll").call(listOf(items.toList()))

    suspend fun bind(type: String, socket: ComponentResource, net: ComponentResource, v6: Boolean): ComponentVariant {
        val address = WasiAddress.localhost(0, v6).variant()
        assertEquals(err("not-in-progress"), call("$type.finish-bind", socket))
        value("$type.start-bind", socket, net, address)
        assertEquals(err("concurrency-conflict"), call("$type.start-bind", socket, net, address))
        assertEquals(err("invalid-state"), call("$type.local-address", socket))
        val subscription = call("$type.subscribe", socket) as Pollable
        assertTrue(subscription.ready())
        value("$type.finish-bind", socket)
        assertEquals(err("invalid-state"), call("$type.start-bind", socket, net, address))
        subscription.drop()
        return value("$type.local-address", socket) as ComponentVariant
    }

    suspend fun settings(type: String, socket: ComponentResource) {
        val tcp = type == "tcp-socket"
        val hop = if (tcp) "hop-limit" else "unicast-hop-limit"
        val options = mutableMapOf<String, Any>(hop to 32, "send-buffer-size" to 16384L, "receive-buffer-size" to 16384L)
        if (tcp) {
            value("$type.set-listen-backlog-size", socket, 8L)
            options += mapOf("keep-alive-enabled" to true, "keep-alive-count" to 4,
                "keep-alive-idle-time" to 90_000_000_000L, "keep-alive-interval" to 10_000_000_000L)
        }
        assertEquals(err("invalid-argument"), call("$type.set-$hop", socket, 0))
        for ((key, requested) in options) {
            val result = call("$type.set-$key", socket, requested)
            if (result == err("not-supported")) {
                value("$type.$key", socket)
            } else {
                assertEquals(ok(), result, key)
                assertEquals(requested, value("$type.$key", socket))
            }
        }
    }

    suspend fun tcp(network: ComponentResource, v6: Boolean) {
        val family = if (v6) "ipv6" else "ipv4"
        val server = value("create-tcp-socket", family) as ComponentResource
        assertEquals(family, call("tcp-socket.address-family", server))
        assertEquals(err("invalid-state"), call("tcp-socket.start-listen", server))
        val listening = call("tcp-socket.subscribe", server) as Pollable
        val address = bind("tcp-socket", server, network, v6)
        settings("tcp-socket", server)
        value("tcp-socket.start-listen", server)
        assertEquals(false, call("tcp-socket.is-listening", server))
        value("tcp-socket.finish-listen", server)
        assertEquals(true, call("tcp-socket.is-listening", server))
        assertEquals(err("would-block"), call("tcp-socket.accept", server))
        assertFalse(listening.ready())
        val pending = CoroutineScope(currentCoroutineContext()).async(start = CoroutineStart.UNDISPATCHED) {
            poll(listening)
        }
        assertFalse(pending.isCompleted)
        pending.cancelAndJoin()

        val client = value("create-tcp-socket", family) as ComponentResource
        val connecting = call("tcp-socket.subscribe", client) as Pollable
        value("tcp-socket.start-connect", client, network, address)
        connecting.block()
        val (read, write) = value("tcp-socket.finish-connect", client) as List<*>
        assertEquals(err("not-in-progress"), call("tcp-socket.finish-connect", client))
        assertEquals(address, value("tcp-socket.remote-address", client))
        assertEquals(listOf(0, 1), poll(listening, listening))
        val (peer, input, output) = value("tcp-socket.accept", server) as List<*>
        assertEquals(value("tcp-socket.local-address", client), value("tcp-socket.remote-address", peer))
        assertEquals(ok(), (write as Output).write(byteArrayOf(1, 2, 3), true))
        val received = (input as Input).read(3, blocking = true)
        assertContentEquals(byteArrayOf(1, 2, 3), received.value as ByteArray)
        value("tcp-socket.shutdown", client, "send")
        value("tcp-socket.shutdown", client, "send")
        assertEquals(err(ComponentVariant("closed")), write.checkWrite())
        assertEquals(err(ComponentVariant("closed")), input.read(1, blocking = true))
        value("tcp-socket.shutdown", peer, "both")
        for (resource in listOf(input, output, peer, read, write, connecting, client, listening, server)) {
            (resource as ComponentResource).drop()
        }
        assertEquals(0, host.sockets.count)
    }

    suspend fun udp(network: ComponentResource, v6: Boolean) {
        val family = if (v6) "ipv6" else "ipv4"
        val server = value("create-udp-socket", family) as ComponentResource
        val client = value("create-udp-socket", family) as ComponentResource
        assertEquals(family, call("udp-socket.address-family", server))
        assertEquals(err("invalid-state"), call("udp-socket.stream", server, option(null)))
        val dest = bind("udp-socket", server, network, v6)
        val source = bind("udp-socket", client, network, v6)
        settings("udp-socket", server)
        val (input, response) = value("udp-socket.stream", server, option(null)) as List<*>
        val (answers, output) = value("udp-socket.stream", client, option(dest)) as List<*>
        assertEquals(dest, value("udp-socket.remote-address", client))
        assertFailsWith<ComponentTrap> { call("udp-socket.stream", client, option(null)) }
        val readable = call("incoming-datagram-stream.subscribe", input) as Pollable
        val writable = call("outgoing-datagram-stream.subscribe", output) as Pollable
        assertEquals(listOf(1), poll(readable, writable))
        val send = "outgoing-datagram-stream.send"
        val check = "outgoing-datagram-stream.check-send"
        val receive = "incoming-datagram-stream.receive"
        fun packet(data: ByteArray, address: ComponentVariant? = null) =
            ComponentRecord("data" to data, "remote-address" to option(address))
        val empty = packet(byteArrayOf())
        val good = packet(byteArrayOf(4, 5))
        val other = packet(byteArrayOf(6), source)
        assertFailsWith<ComponentTrap> { call(send, output, listOf(good)) }
        assertEquals(emptyList<Any>(), value(receive, input, 5L))
        assertTrue((value(check, output) as Long) >= 3)
        assertEquals(2L, value(send, output, listOf(good, empty, other)))
        assertFailsWith<ComponentTrap> { call(send, output, listOf(good)) }
        value(check, output)
        assertEquals(err("invalid-argument"), call(send, output, listOf(other)))
        value(check, response)
        assertEquals(err("invalid-argument"), call(send, response, listOf(good)))
        assertEquals(listOf(0), poll(readable))
        assertEquals(emptyList<Any>(), value(receive, input, 0L))
        for (bytes in listOf(byteArrayOf(4, 5), byteArrayOf())) {
            readable.block()
            val datagram = (value(receive, input, 1L) as List<*>).single() as ComponentRecord
            assertContentEquals(bytes, datagram["data"] as ByteArray)
            assertEquals(source, datagram["remote-address"])
        }
        for (resource in listOf(readable, writable, input, output, response, answers)) {
            (resource as ComponentResource).drop()
        }
        val again = value("udp-socket.stream", client, option(null)) as List<*>
        assertEquals(err("invalid-state"), call("udp-socket.remote-address", client))
        for (entry in again) (entry as ComponentResource).drop()
        server.drop()
        client.drop()
        assertEquals(0, host.sockets.count)
    }
}

class Preview2NetworkTest {
    @Test
    fun bothFamiliesThroughAllInstalledSocketContracts(): Unit = runBlocking {
        withTimeout(15_000L) {
            with(P2Network(WasiNetwork())) {
                val network = call("instance-network") as ComponentResource
                val stream = value("resolve-addresses", network, "localhost") as ComponentResource
                val pollable = call("resolve-address-stream.subscribe", stream) as Pollable
                pollable.block()
                val next = "resolve-address-stream.resolve-next-address"
                for (v6 in listOf(false, true)) {
                    val addr = WasiAddress.localhost(0, v6)
                    assertEquals(option(ComponentVariant(addr.family, addr.ip)), value(next, stream))
                    tcp(network, v6)
                    udp(network, v6)
                }
                assertEquals(option(null), value(next, stream))
                pollable.drop()
                stream.drop()
                network.drop()
                val installed = b.interfaces.filterKeys { it.startsWith("wasi:sockets/") && it.endsWith("@0.2.12") }
                    .flatMap { (name, members) ->
                        members.keys.map { name.substringAfter('/').substringBefore('@') + "#" + it }
                    }.toSet()
                assertEquals(52, installed.size)
                assertEquals(installed, called)
            }
        }
    }

    @Test
    fun denialCrossVersionQuotaAndInvalidResourceOrder(): Unit = runBlocking {
        with(P2Network(null)) {
            val net = call("instance-network") as ComponentResource
            assertEquals(err("access-denied"), call("resolve-addresses", net, "localhost"))
            assertEquals(err("access-denied"), call("create-tcp-socket", "ipv4"))
            net.drop()
        }
        with(P2Network(WasiNetwork(maxSockets = 1))) {
            val tcp = value("create-tcp-socket", "ipv4") as ComponentResource
            val net = call("instance-network") as ComponentResource
            val endpoint = WasiAddress(listOf(192, 0, 2, 1), 443).variant()
            val other = b.member("sockets/types", "[static]udp-socket.create", "0.3.3")
            assertEquals(err(ComponentVariant("out-of-memory")), other.call(listOf("ipv4")))
            assertEquals(err("access-denied"), call("tcp-socket.start-connect", tcp, net, endpoint))
            assertEquals(0, host.sockets.count)
            tcp.drop()
            val udp = value("create-udp-socket", "ipv4") as ComponentResource
            val pollable = call("udp-socket.subscribe", udp) as Pollable
            assertFailsWith<ComponentTrap> { udp.drop() }
            assertEquals(0, host.sockets.count)
            pollable.drop()
            net.drop()
        }
    }

    @Test
    fun resolutionIsNonBlockingAndDropCancelsTheOperation(): Unit = runBlocking {
        withTimeout(5_000) {
            val cancelled = CompletableDeferred<Unit>()
            with(P2Network(WasiNetwork(lookup = {
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }))) {
                val net = call("instance-network") as ComponentResource
                assertEquals(err("invalid-argument"), call("resolve-addresses", net, "x..y"))
                val stream = value("resolve-addresses", net, "blocked.test") as ComponentResource
                val poll = call("resolve-address-stream.subscribe", stream) as Pollable
                assertFalse(poll.ready())
                assertEquals(err("would-block"), call("resolve-address-stream.resolve-next-address", stream))
                poll.drop()
                stream.drop()
                cancelled.await()
                net.drop()
            }
        }
    }
}
