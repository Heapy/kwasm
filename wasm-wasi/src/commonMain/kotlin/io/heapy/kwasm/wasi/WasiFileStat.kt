package io.heapy.kwasm.wasi

import io.heapy.kwasm.wasi.WasiFileStatSetTimesFlags.ACCESS_TIME
import io.heapy.kwasm.wasi.WasiFileStatSetTimesFlags.ACCESS_TIME_NOW
import io.heapy.kwasm.wasi.WasiFileStatSetTimesFlags.MODIFICATION_TIME
import io.heapy.kwasm.wasi.WasiFileStatSetTimesFlags.MODIFICATION_TIME_NOW

internal const val FILESTAT_SIZE = 64
private const val CLOCK_REALTIME = 0

internal fun GuestMemory.writeFileStat(
    resultAddress: Long,
    fileType: WasiFileType,
    stat: WasiFileStat,
) {
    check(resultAddress, FILESTAT_SIZE)
    zero(resultAddress, FILESTAT_SIZE)
    writeU64(resultAddress, stat.deviceId)
    writeU64(resultAddress + 8, stat.inode)
    writeU8(resultAddress + 16, fileType.code)
    writeU64(resultAddress + 24, stat.linkCount)
    writeU64(resultAddress + 32, stat.size)
    writeU64(resultAddress + 40, stat.accessTimeNanos)
    writeU64(resultAddress + 48, stat.modificationTimeNanos)
    writeU64(resultAddress + 56, stat.changeTimeNanos)
}

internal fun validateFileTimes(flags: Int) {
    if (flags and WasiFileStatSetTimesFlags.ALL.inv() != 0 ||
        flags and ACCESS_TIME != 0 && flags and ACCESS_TIME_NOW != 0 ||
        flags and MODIFICATION_TIME != 0 && flags and MODIFICATION_TIME_NOW != 0
    ) {
        fail(WasiErrno.INVAL)
    }
}

/** Resolve both NOW flags from a single sample after checking descriptor rights. */
internal inline fun WasiClock.applyFileTimes(
    flags: Int,
    access: ULong,
    modification: ULong,
    update: (ULong?, ULong?) -> Unit,
) {
    val now = if (flags and (ACCESS_TIME_NOW or MODIFICATION_TIME_NOW) != 0) {
        timeNanos(CLOCK_REALTIME, 0u) ?: fail(WasiErrno.INVAL)
    } else {
        null
    }
    update(
        when {
            flags and ACCESS_TIME != 0 -> access
            flags and ACCESS_TIME_NOW != 0 -> now
            else -> null
        },
        when {
            flags and MODIFICATION_TIME != 0 -> modification
            flags and MODIFICATION_TIME_NOW != 0 -> now
            else -> null
        },
    )
}
