@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.tck

import kotlinx.cinterop.*
import kotlinx.coroutines.delay
import platform.posix.*

/** A separate loopback peer exercises the platform transport without calling the guest's WASI host. */
internal suspend fun connectLoopback(port: Int): ComponentPeer = memScoped {
    val result = alloc<CPointerVar<addrinfo>>()
    check(getaddrinfo("127.0.0.1", port.toString(), null, result.ptr) == 0)
    try {
        val addr = checkNotNull(result.value).pointed
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        check(fd >= 0)
        try {
            check(connect(fd, addr.ai_addr, addr.ai_addrlen) == 0) { "loopback connect failed: ${posix_errno()}" }
            check(fcntl(fd, F_SETFL, O_NONBLOCK) == 0)
            NativePeer(fd)
        } catch (failure: Throwable) {
            close(fd)
            throw failure
        }
    } finally {
        freeaddrinfo(result.value)
    }
}

private class NativePeer(val fd: Int) : ComponentPeer {
    private suspend fun transfer(data: ByteArray, sending: Boolean) {
        var offset = 0
        while (offset < data.size) {
            val n = data.usePinned {
                val size = (data.size - offset).convert<ULong>()
                if (sending) platform.posix.send(fd, it.addressOf(offset), size, 0)
                else recv(fd, it.addressOf(offset), size, 0)
            }.toInt()
            when {
                n > 0 -> offset += n
                n == 0 -> error("peer closed before transfer completed")
                posix_errno() == EAGAIN || posix_errno() == EINTR || posix_errno() == EWOULDBLOCK -> delay(1)
                else -> error("peer transfer failed: ${posix_errno()}")
            }
        }
    }

    override suspend fun send(bytes: ByteArray) { transfer(bytes, true) }
    override suspend fun receive(size: Int) = ByteArray(size).also { transfer(it, false) }
    override fun close() { platform.posix.close(fd) }
}
