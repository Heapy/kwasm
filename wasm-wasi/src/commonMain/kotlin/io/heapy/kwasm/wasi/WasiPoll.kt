package io.heapy.kwasm.wasi

import io.heapy.kwasm.binary.ValType.I32
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

private const val SUBSCRIPTION_SIZE = 48
private const val EVENT_SIZE = 32
private const val EVENTTYPE_CLOCK = 0
private const val EVENTTYPE_FD_READ = 1
private const val EVENTTYPE_FD_WRITE = 2
private const val SUBSCRIPTION_CLOCK_ABSTIME = 1
private const val SUBSCRIPTION_CLOCK_FLAGS_ALL = SUBSCRIPTION_CLOCK_ABSTIME
private const val NANOS_PER_MILLISECOND: ULong = 1_000_000uL

internal fun WasiOperations.registerPoll() {
    errno("poll_oneoff", I32, I32, I32, I32) { memory, args ->
        pollOneoff(
            memory = memory,
            subscriptionsAddress = ptr(args, 0),
            eventsAddress = ptr(args, 1),
            subscriptionCount = size(args, 2),
            resultAddress = ptr(args, 3),
        )
    }
}

private suspend fun WasiProcess.pollOneoff(
    memory: GuestMemory,
    subscriptionsAddress: Long,
    eventsAddress: Long,
    subscriptionCount: Int,
    resultAddress: Long,
): WasiErrno {
    if (subscriptionCount !in 1..config.limits.maxPollSubscriptions) fail(WasiErrno.INVAL)
    val subscriptionsBytes = checkedProduct(subscriptionCount, SUBSCRIPTION_SIZE)
    val eventsBytes = checkedProduct(subscriptionCount, EVENT_SIZE)
    memory.check(subscriptionsAddress, subscriptionsBytes)
    memory.check(eventsAddress, eventsBytes)
    memory.check(resultAddress, 4)

    // Decode the entire input before a host call can suspend or an
    // overlapping output event can overwrite a later subscription.
    val subscriptions = Array(subscriptionCount) { index ->
        readSubscription(memory, subscriptionsAddress + index * SUBSCRIPTION_SIZE.toLong())
    }
    // Establish all deadlines before a descriptor lookup can suspend.
    var clocks = 0
    var earliest = ULong.MAX_VALUE
    for (subscription in subscriptions) {
        if (subscription is PollSubscription.Clock) {
            clocks++
            subscription.remainingNanos = clockWaitNanos(subscription)
            earliest = minOf(earliest, subscription.remainingNanos)
        }
    }
    val elapsed = if (clocks == subscriptions.size) {
        waitForClocks(earliest)
    } else {
        val start = if (clocks == 0) null else TimeSource.Monotonic.markNow()
        var elapsed: ULong
        while (true) {
            var ready = false
            for (subscription in subscriptions) {
                if (subscription !is PollSubscription.FileDescriptor) continue
                pollDescriptor(subscription)
                if (subscription.ready) ready = true
            }
            elapsed = start?.elapsedNow()?.inWholeNanoseconds?.toULong() ?: 0uL
            if (ready || elapsed >= earliest) break
            delay(1)
        }
        elapsed
    }
    var count = 0
    for (subscription in subscriptions) {
        if (subscription is PollSubscription.Clock && subscription.remainingNanos > elapsed) continue
        if (subscription is PollSubscription.FileDescriptor && !subscription.ready) continue
        writeEvent(memory, eventsAddress + count * EVENT_SIZE.toLong(), subscription)
        count++
    }
    memory.writeU32(resultAddress, count.toUInt())
    return WasiErrno.SUCCESS
}

private fun readSubscription(
    memory: GuestMemory,
    address: Long,
): PollSubscription {
    val userdata = memory.readU64(address)
    return when (val type = memory.readU8(address + 8)) {
        EVENTTYPE_CLOCK -> {
            val flags = memory.readU16(address + 40)
            if (flags and SUBSCRIPTION_CLOCK_FLAGS_ALL.inv() != 0) {
                fail(WasiErrno.INVAL)
            }
            PollSubscription.Clock(
                userdata = userdata,
                clockId = memory.readU32(address + 16).toInt(),
                timeoutNanos = memory.readU64(address + 24),
                precisionNanos = memory.readU64(address + 32),
                absolute = flags and SUBSCRIPTION_CLOCK_ABSTIME != 0,
            )
        }
        EVENTTYPE_FD_READ,
        EVENTTYPE_FD_WRITE,
        -> PollSubscription.FileDescriptor(
            userdata = userdata,
            type = type,
            fd = memory.readU32(address + 16).toInt(),
        )
        else -> fail(WasiErrno.INVAL)
    }
}

private fun WasiProcess.clockWaitNanos(subscription: PollSubscription.Clock): ULong {
    val now = config.clock.timeNanos(subscription.clockId, subscription.precisionNanos)
        ?: fail(WasiErrno.INVAL)
    return when {
        !subscription.absolute -> subscription.timeoutNanos
        subscription.timeoutNanos > now -> subscription.timeoutNanos - now
        else -> 0u
    }
}

private suspend fun WasiProcess.pollDescriptor(subscription: PollSubscription.FileDescriptor) {
    val descriptor = descriptors.getOrNull(subscription.fd)
    val read = subscription.type == EVENTTYPE_FD_READ
    val direction = when {
        !read -> WasiRights.FD_WRITE
        descriptor is SocketDescriptor && descriptor.socket.kind == WasiSocketKind.Listener -> WasiRights.SOCK_ACCEPT
        else -> WasiRights.FD_READ
    }
    subscription.ready = true
    when {
        descriptor == null -> subscription.error = WasiErrno.BADF
        !descriptor.rightsBase.includesRights(WasiRights.POLL_FD_READWRITE or direction) ->
            subscription.error = WasiErrno.NOTCAPABLE
        descriptor is SocketDescriptor -> {
            try {
                val event = descriptor.socket.ready(write = !read)
                if (event == null) subscription.ready = false
                else {
                    subscription.hangup = event.hangup
                    subscription.readableBytes = event.bytes
                }
            } catch (failure: WasiSocketException) {
                subscription.error = failure.errno
            }
        }
        read && descriptor is FileDescriptor -> {
            try {
                val size = descriptor.file.size()
                if (size < 0) fail(WasiErrno.IO)
                subscription.readableBytes = (size - descriptor.position).coerceAtLeast(0).toULong()
            } catch (failure: WasiFileSystemException) {
                subscription.error = failure.errno
            }
        }
    }
}

private fun writeEvent(
    memory: GuestMemory,
    address: Long,
    subscription: PollSubscription,
) {
    memory.zero(address, EVENT_SIZE)
    memory.writeU64(address, subscription.userdata)
    when (subscription) {
        is PollSubscription.Clock -> memory.writeU8(address + 10, EVENTTYPE_CLOCK)
        is PollSubscription.FileDescriptor -> {
            memory.writeU16(address + 8, subscription.error.code)
            memory.writeU8(address + 10, subscription.type)
            memory.writeU64(address + 16, subscription.readableBytes)
            if (subscription.hangup) memory.writeU16(address + 24, 1)
        }
    }
}

private sealed interface PollSubscription {
    val userdata: ULong

    class Clock(
        override val userdata: ULong,
        val clockId: Int,
        val timeoutNanos: ULong,
        val precisionNanos: ULong,
        val absolute: Boolean,
    ) : PollSubscription {
        var remainingNanos: ULong = 0u
    }

    class FileDescriptor(
        override val userdata: ULong,
        val type: Int,
        val fd: Int,
    ) : PollSubscription {
        var ready = false
        var hangup = false
        var error: WasiErrno = WasiErrno.SUCCESS
        var readableBytes: ULong = 0u
    }
}

private suspend fun waitForClocks(nanos: ULong): ULong {
    if (nanos == 0uL) return 0u
    // Round up without overflowing large unsigned timeouts. More than one
    // subscription can expire before the dispatcher resumes the guest.
    val milliseconds = (nanos - 1uL) / NANOS_PER_MILLISECOND + 1uL
    val start = TimeSource.Monotonic.markNow()
    delay(milliseconds.toLong())
    return maxOf(nanos, start.elapsedNow().inWholeNanoseconds.toULong())
}
