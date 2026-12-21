package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentVariant
import io.heapy.kwasm.wasi.components.SocketOption.*

private val ComponentResource.socket get() = this as Sockets.Socket

internal fun Host.preview3Sockets(b: WasiBindings) {
    val sockets = Sockets(this)
    P3SocketsIpNameLookup(b).resolveAddresses { name -> networkOp { sockets.policy.resolve(name) } }
    P3SocketsTypes(b).apply {
        tcpSocketConnect { s, address -> networkOp { s.socket.connect(WasiAddress.from(address)) } }
        tcpSocketListen { networkOp { it.socket.listen() } }
        tcpSocketGetIsListening { it.socket.listening }
        tcpSocketReceive { it.socket.receive() }
        tcpSocketSend { s, data -> s.socket.send(data) }
        udpSocketConnect { s, address -> networkOp { s.socket.connect(WasiAddress.from(address)) } }
        udpSocketDisconnect { networkOp { it.socket.disconnect() } }
        udpSocketSend { s, data, target -> networkOp {
            s.socket.sendTo(data, (target.value as? ComponentVariant)?.let(WasiAddress::from))
        } }
        udpSocketReceive { networkOp { it.socket.packet() } }

        tcpSocketCreate { family -> networkOp { sockets.create(tcp = true, ipv6 = family == "ipv6") } }
        tcpSocketBind { s, address -> networkOp { s.socket.bind(WasiAddress.from(address)) } }
        tcpSocketGetLocalAddress { networkOp { it.socket.local.variant() } }
        tcpSocketGetRemoteAddress { networkOp { it.socket.peer.variant() } }
        tcpSocketGetAddressFamily { it.socket.family }
        tcpSocketSetListenBacklogSize { s, v -> networkOp { s.socket.set(Backlog, v) } }
        tcpSocketGetKeepAliveEnabled { networkOp { it.socket.get(KeepAlive) != 0L } }
        tcpSocketSetKeepAliveEnabled { s, v -> networkOp { s.socket.set(KeepAlive, if (v) 1L else 0L) } }
        tcpSocketGetKeepAliveIdleTime { networkOp { it.socket.get(Idle) } }
        tcpSocketSetKeepAliveIdleTime { s, v -> networkOp { s.socket.set(Idle, v) } }
        tcpSocketGetKeepAliveInterval { networkOp { it.socket.get(Interval) } }
        tcpSocketSetKeepAliveInterval { s, v -> networkOp { s.socket.set(Interval, v) } }
        tcpSocketGetKeepAliveCount { networkOp { it.socket.get(Count).toInt() } }
        tcpSocketSetKeepAliveCount { s, v -> networkOp { s.socket.set(Count, v.toLong()) } }
        tcpSocketGetHopLimit { networkOp { it.socket.get(Hop).toInt() } }
        tcpSocketSetHopLimit { s, v -> networkOp { s.socket.set(Hop, v.toLong()) } }
        tcpSocketGetSendBufferSize { networkOp { it.socket.get(Send) } }
        tcpSocketSetSendBufferSize { s, v -> networkOp { s.socket.set(Send, v) } }
        tcpSocketGetReceiveBufferSize { networkOp { it.socket.get(Receive) } }
        tcpSocketSetReceiveBufferSize { s, v -> networkOp { s.socket.set(Receive, v) } }

        udpSocketCreate { family -> networkOp { sockets.create(tcp = false, ipv6 = family == "ipv6") } }
        udpSocketBind { s, address -> networkOp { s.socket.bind(WasiAddress.from(address)) } }
        udpSocketGetLocalAddress { networkOp { it.socket.local.variant() } }
        udpSocketGetRemoteAddress { networkOp { it.socket.peer.variant() } }
        udpSocketGetAddressFamily { it.socket.family }
        udpSocketGetUnicastHopLimit { networkOp { it.socket.get(Hop).toInt() } }
        udpSocketSetUnicastHopLimit { s, v -> networkOp { s.socket.set(Hop, v.toLong()) } }
        udpSocketGetSendBufferSize { networkOp { it.socket.get(Send) } }
        udpSocketSetSendBufferSize { s, v -> networkOp { s.socket.set(Send, v) } }
        udpSocketGetReceiveBufferSize { networkOp { it.socket.get(Receive) } }
        udpSocketSetReceiveBufferSize { s, v -> networkOp { s.socket.set(Receive, v) } }
    }
}
