package io.heapy.kwasm.tck

import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun connectLoopback(port: Int): ComponentPeer = withContext(Dispatchers.IO) {
    val socket = Socket()
    try {
        socket.soTimeout = 10_000
        socket.connect(InetSocketAddress("127.0.0.1", port), 10_000)
        object : ComponentPeer {
            override suspend fun send(bytes: ByteArray) = withContext(Dispatchers.IO) {
                socket.getOutputStream().write(bytes)
            }

            override suspend fun receive(size: Int) = withContext(Dispatchers.IO) {
                socket.getInputStream().readNBytes(size)
            }

            override fun close() { socket.close() }
        }
    } catch (failure: Throwable) {
        socket.close()
        throw failure
    }
}
