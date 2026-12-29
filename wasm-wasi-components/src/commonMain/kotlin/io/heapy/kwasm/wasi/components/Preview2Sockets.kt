package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.wasi.components.SocketOption.*

private val ComponentResource.handle get() = this as Preview2Socket

internal fun Host.preview2Sockets(b: WasiBindings) {
    P2SocketsInstanceNetwork(b).instanceNetwork { Network(sockets) }
    P2SocketsIpNameLookup(b).apply {
        resolveAddresses { network, name -> socketOp { lookup(sockets.requireNetwork(network), name) } }
        resolveAddressStreamResolveNextAddress { socketOp { (it as Addresses).next() } }
        resolveAddressStreamSubscribe { (it as Addresses).subscribe() }
    }

    P2SocketsTcpCreateSocket(b).createTcpSocket { family -> socketOp {
        Preview2Socket(this, sockets.create(tcp = true, ipv6 = family == "ipv6"))
    } }
    P2SocketsTcp(b).apply {
        tcpSocketStartBind { s, n, addr -> socketOp { s.handle.bind(n, addr) } }
        tcpSocketFinishBind { socketOp { it.handle.finishBind() } }
        tcpSocketStartConnect { s, n, addr -> socketOp { s.handle.connect(n, addr) } }
        tcpSocketFinishConnect { socketOp { it.handle.finishConnect() } }
        tcpSocketStartListen { socketOp { it.handle.listen() } }
        tcpSocketFinishListen { socketOp { it.handle.finishListen() } }
        tcpSocketAccept { socketOp { it.handle.accept() } }
        tcpSocketLocalAddress { socketOp { it.handle.local } }
        tcpSocketRemoteAddress { socketOp { it.handle.peer } }
        tcpSocketIsListening { it.handle.listening }
        tcpSocketAddressFamily { it.handle.socket.family }
        tcpSocketSubscribe { it.handle.subscribe() }
        tcpSocketShutdown { s, direction -> socketOp { s.handle.shutdown(direction) } }

        tcpSocketSetListenBacklogSize { s, v -> socketOp { s.handle.socket.set(Backlog, v) } }
        tcpSocketKeepAliveEnabled { socketOp { it.handle.socket.get(KeepAlive) != 0L } }
        tcpSocketSetKeepAliveEnabled { s, v -> socketOp { s.handle.socket.set(KeepAlive, if (v) 1L else 0L) } }
        tcpSocketKeepAliveIdleTime { socketOp { it.handle.socket.get(Idle) } }
        tcpSocketSetKeepAliveIdleTime { s, v -> socketOp { s.handle.socket.set(Idle, v) } }
        tcpSocketKeepAliveInterval { socketOp { it.handle.socket.get(Interval) } }
        tcpSocketSetKeepAliveInterval { s, v -> socketOp { s.handle.socket.set(Interval, v) } }
        tcpSocketKeepAliveCount { socketOp { it.handle.socket.get(Count).toInt() } }
        tcpSocketSetKeepAliveCount { s, v -> socketOp { s.handle.socket.set(Count, v.toLong()) } }
        tcpSocketHopLimit { socketOp { it.handle.socket.get(Hop).toInt() } }
        tcpSocketSetHopLimit { s, v -> socketOp { s.handle.socket.set(Hop, v.toLong()) } }
        tcpSocketSendBufferSize { socketOp { it.handle.socket.get(Send) } }
        tcpSocketSetSendBufferSize { s, v -> socketOp { s.handle.socket.set(Send, v) } }
        tcpSocketReceiveBufferSize { socketOp { it.handle.socket.get(Receive) } }
        tcpSocketSetReceiveBufferSize { s, v -> socketOp { s.handle.socket.set(Receive, v) } }
    }

    P2SocketsUdpCreateSocket(b).createUdpSocket { family -> socketOp {
        Preview2Socket(this, sockets.create(tcp = false, ipv6 = family == "ipv6"))
    } }
    P2SocketsUdp(b).apply {
        udpSocketStartBind { s, n, addr -> socketOp { s.handle.bind(n, addr) } }
        udpSocketFinishBind { socketOp { it.handle.finishBind() } }
        udpSocketStream { s, target -> socketOp { s.handle.stream(target) } }
        udpSocketLocalAddress { socketOp { it.handle.local } }
        udpSocketRemoteAddress { socketOp { it.handle.peer } }
        udpSocketAddressFamily { it.handle.socket.family }
        udpSocketSubscribe { it.handle.subscribe() }

        incomingDatagramStreamReceive { s, max -> socketOp { (s as IncomingDatagrams).receive(max) } }
        incomingDatagramStreamSubscribe { (it as IncomingDatagrams).subscribe() }
        outgoingDatagramStreamCheckSend { socketOp { (it as OutgoingDatagrams).checkSend() } }
        outgoingDatagramStreamSend { s, items -> socketOp { (s as OutgoingDatagrams).send(items) } }
        outgoingDatagramStreamSubscribe { (it as OutgoingDatagrams).subscribe() }

        udpSocketUnicastHopLimit { socketOp { it.handle.socket.get(Hop).toInt() } }
        udpSocketSetUnicastHopLimit { s, v -> socketOp { s.handle.socket.set(Hop, v.toLong()) } }
        udpSocketSendBufferSize { socketOp { it.handle.socket.get(Send) } }
        udpSocketSetSendBufferSize { s, v -> socketOp { s.handle.socket.set(Send, v) } }
        udpSocketReceiveBufferSize { socketOp { it.handle.socket.get(Receive) } }
        udpSocketSetReceiveBufferSize { s, v -> socketOp { s.handle.socket.set(Receive, v) } }
    }
}
