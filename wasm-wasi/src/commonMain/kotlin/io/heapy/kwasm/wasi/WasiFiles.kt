package io.heapy.kwasm.wasi

import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.I64

private const val ADVICE_NORMAL = 0
private const val ADVICE_NOREUSE = 5
private const val FDSTAT_SIZE = 24
private const val PRESTAT_SIZE = 8
private const val DIRENT_SIZE = 24

internal fun WasiOperations.registerFiles() {
    errno("fd_advise", I32, I64, I64, I32) { _, args ->
        val fd = i32(args, 0)
        val offset = i64(args, 1).toULong()
        val length = i64(args, 2).toULong()
        val advice = i32(args, 3)
        if (advice !in ADVICE_NORMAL..ADVICE_NOREUSE) fail(WasiErrno.INVAL)
        val descriptor = descriptors[fd]
        descriptor.requireRight(WasiRights.FD_ADVISE)
        val file = descriptor.regularFile()
        val signedOffset = signedFileSize(offset, WasiErrno.OVERFLOW)
        val signedLength = signedFileSize(length, WasiErrno.OVERFLOW)
        if (signedOffset > Long.MAX_VALUE - signedLength) fail(WasiErrno.OVERFLOW)
        file.file.advise(signedOffset, signedLength, advice)
        WasiErrno.SUCCESS
    }

    errno("fd_allocate", I32, I64, I64) { _, args ->
        val fd = i32(args, 0)
        val offset = i64(args, 1).toULong()
        val length = i64(args, 2).toULong()
        val descriptor = descriptors[fd]
        descriptor.requireRight(WasiRights.FD_ALLOCATE)
        val file = descriptor.regularFile()
        val signedOffset = signedFileSize(offset, WasiErrno.FBIG)
        val signedLength = signedFileSize(length, WasiErrno.FBIG)
        if (signedOffset > Long.MAX_VALUE - signedLength) fail(WasiErrno.FBIG)
        file.file.allocate(signedOffset, signedLength)
        WasiErrno.SUCCESS
    }

    errno("fd_close", I32) { _, args ->
        descriptors.close(i32(args, 0))
        WasiErrno.SUCCESS
    }

    errno("fd_datasync", I32) { _, args ->
        fdSync(i32(args, 0), dataOnly = true)
    }

    errno("fd_fdstat_get", I32, I32) { memory, args ->
        val fd = i32(args, 0)
        val resultAddress = ptr(args, 1)
        val descriptor = descriptors[fd]
        memory.check(resultAddress, FDSTAT_SIZE)
        memory.zero(resultAddress, FDSTAT_SIZE)
        memory.writeU8(resultAddress, descriptor.fileType.code)
        memory.writeU16(resultAddress + 2, descriptor.flags)
        memory.writeU64(resultAddress + 8, descriptor.rightsBase)
        memory.writeU64(resultAddress + 16, descriptor.rightsInheriting)
        WasiErrno.SUCCESS
    }

    errno("fd_fdstat_set_flags", I32, I32) { _, args ->
        descriptors.setFlags(i32(args, 0), i32(args, 1))
    }

    errno("fd_fdstat_set_rights", I32, I64, I64) { _, args ->
        descriptors.setRights(
            fd = i32(args, 0),
            rightsBase = i64(args, 1).toULong(),
            rightsInheriting = i64(args, 2).toULong(),
        )
    }

    errno("fd_filestat_get", I32, I32) { memory, args ->
        val fd = i32(args, 0)
        val resultAddress = ptr(args, 1)
        val descriptor = descriptors[fd]
        descriptor.requireRight(WasiRights.FD_FILESTAT_GET)
        memory.check(resultAddress, FILESTAT_SIZE)
        val stat =
            when (descriptor) {
                is FileDescriptor -> descriptor.file.stat()
                is DirectoryDescriptor -> descriptor.directory.statSelf()
                is SocketDescriptor,
                is InputDescriptor,
                is OutputDescriptor,
                -> WasiFileStat(size = 0u)
            }
        memory.writeFileStat(resultAddress, descriptor.fileType, stat)
        WasiErrno.SUCCESS
    }

    errno("fd_filestat_set_size", I32, I64) { _, args ->
        val fd = i32(args, 0)
        val size = i64(args, 1).toULong()
        val descriptor = descriptors[fd]
        descriptor.requireRight(WasiRights.FD_FILESTAT_SET_SIZE)
        descriptor.regularFile().file.setSize(signedFileSize(size, WasiErrno.FBIG))
        WasiErrno.SUCCESS
    }

    errno("fd_filestat_set_times", I32, I64, I64, I32) { _, args ->
        val fd = i32(args, 0)
        val accessTimeNanos = i64(args, 1).toULong()
        val modificationTimeNanos = i64(args, 2).toULong()
        val flags = i32(args, 3)
        validateFileTimes(flags)
        val descriptor = descriptors[fd]
        descriptor.requireRight(WasiRights.FD_FILESTAT_SET_TIMES)
        config.clock.applyFileTimes(flags, accessTimeNanos, modificationTimeNanos) { access, modification ->
            when (descriptor) {
                is FileDescriptor -> descriptor.file.setTimes(access, modification)
                is DirectoryDescriptor -> descriptor.directory.setTimesSelf(access, modification)
                is InputDescriptor, is OutputDescriptor, is SocketDescriptor -> fail(WasiErrno.SPIPE)
            }
        }
        WasiErrno.SUCCESS
    }

    errno("fd_prestat_get", I32, I32) { memory, args ->
        val fd = i32(args, 0)
        val resultAddress = ptr(args, 1)
        val directory = descriptors[fd] as? DirectoryDescriptor ?: fail(WasiErrno.BADF)
        val preopenName = directory.preopenName ?: fail(WasiErrno.BADF)
        memory.check(resultAddress, PRESTAT_SIZE)
        memory.zero(resultAddress, PRESTAT_SIZE)
        memory.writeU8(resultAddress, 0)
        memory.writeU32(resultAddress + 4, preopenName.size.toUInt())
        WasiErrno.SUCCESS
    }

    errno("fd_prestat_dir_name", I32, I32, I32) { memory, args ->
        val fd = i32(args, 0)
        val resultAddress = ptr(args, 1)
        val requestedLength = size(args, 2)
        val directory = descriptors[fd] as? DirectoryDescriptor ?: fail(WasiErrno.BADF)
        val preopenName = directory.preopenName ?: fail(WasiErrno.BADF)
        if (requestedLength < preopenName.size) fail(WasiErrno.NAMETOOLONG)
        memory.check(resultAddress, preopenName.size)
        memory.write(resultAddress, preopenName)
        WasiErrno.SUCCESS
    }

    errno("fd_readdir", I32, I32, I32, I64, I32) { memory, args ->
        fdReaddir(
            memory = memory,
            fd = i32(args, 0),
            bufferAddress = ptr(args, 1),
            bufferLength = size(args, 2),
            cookie = i64(args, 3).toULong(),
            resultAddress = ptr(args, 4),
        )
    }

    errno("fd_renumber", I32, I32) { _, args ->
        descriptors.renumber(i32(args, 0), i32(args, 1))
    }

    errno("fd_seek", I32, I64, I32, I32) { memory, args ->
        fdSeek(
            memory = memory,
            fd = i32(args, 0),
            offset = i64(args, 1),
            whence = i32(args, 2),
            resultAddress = ptr(args, 3),
        )
    }

    errno("fd_sync", I32) { _, args ->
        fdSync(i32(args, 0), dataOnly = false)
    }

    errno("fd_tell", I32, I32) { memory, args ->
        fdTell(memory, i32(args, 0), ptr(args, 1))
    }
}

private suspend fun WasiProcess.fdSync(
    fd: Int,
    dataOnly: Boolean,
): WasiErrno {
    val descriptor = descriptors[fd]
    descriptor.requireRight(
        if (dataOnly) WasiRights.FD_DATASYNC else WasiRights.FD_SYNC,
    )
    descriptor.regularFile().file.sync(dataOnly)
    return WasiErrno.SUCCESS
}

private suspend fun WasiProcess.fdReaddir(
    memory: GuestMemory,
    fd: Int,
    bufferAddress: Long,
    bufferLength: Int,
    cookie: ULong,
    resultAddress: Long,
): WasiErrno {
    val descriptor = descriptors[fd] as? DirectoryDescriptor
        ?: fail(WasiErrno.NOTDIR)
    descriptor.requireRight(WasiRights.FD_READDIR)
    memory.check(bufferAddress, bufferLength)
    memory.check(resultAddress, 4)

    if (bufferLength == 0) {
        memory.writeU32(resultAddress, 0u)
        return WasiErrno.SUCCESS
    }

    val children = descriptor.directory.readEntries()
        .onEach(::validateDirectoryEntry)
        .sortedBy { it.name }
    val selfInode = descriptor.directory.statSelf().inode
    val entries = buildList {
        add(WasiDirectoryEntry(".", WasiFileType.DIRECTORY, selfInode))
        add(WasiDirectoryEntry("..", WasiFileType.DIRECTORY))
        addAll(children)
    }
    if (cookie > Int.MAX_VALUE.toULong() || cookie >= entries.size.toULong()) {
        memory.writeU32(resultAddress, 0u)
        return WasiErrno.SUCCESS
    }

    // A guest may offer its entire memory. Keep only a fixed-size
    // header and the current name, including for a partial last record.
    val header = ByteArray(DIRENT_SIZE)
    var used = 0
    for (index in cookie.toInt() until entries.size) {
        if (used == bufferLength) break
        val entry = entries[index]
        val name = entry.name.encodeToByteArray()
        header.writeU64(0, (index + 1).toULong())
        header.writeU64(8, entry.inode)
        header.writeU32(16, name.size.toUInt())
        header[20] = entry.fileType.code.toByte()
        used += memory.writePrefix(bufferAddress + used, header, bufferLength - used)
        if (used == bufferLength) break
        used += memory.writePrefix(bufferAddress + used, name, bufferLength - used)
    }
    memory.writeU32(resultAddress, used.toUInt())
    return WasiErrno.SUCCESS
}

private suspend fun WasiProcess.fdSeek(
    memory: GuestMemory,
    fd: Int,
    offset: Long,
    whence: Int,
    resultAddress: Long,
): WasiErrno {
    if (whence == 1 && offset == 0L) return fdTell(memory, fd, resultAddress)
    val descriptor = descriptors[fd]
    descriptor.requireRight(WasiRights.FD_SEEK)
    val file = descriptor.regularFile()
    memory.check(resultAddress, 8)
    val base =
        when (whence) {
            0 -> 0L
            1 -> file.position
            2 -> file.file.size()
            else -> fail(WasiErrno.INVAL)
        }
    val newPosition = checkedAdd(base, offset)
    if (newPosition < 0) fail(WasiErrno.INVAL)
    file.position = newPosition
    memory.writeU64(resultAddress, newPosition.toULong())
    return WasiErrno.SUCCESS
}

private fun WasiProcess.fdTell(
    memory: GuestMemory,
    fd: Int,
    resultAddress: Long,
): WasiErrno {
    val descriptor = descriptors[fd]
    descriptor.requireRight(WasiRights.FD_TELL)
    val file = descriptor.regularFile()
    memory.writeU64(resultAddress, file.position.toULong())
    return WasiErrno.SUCCESS
}

private fun validateDirectoryEntry(entry: WasiDirectoryEntry) {
    if (entry.name.isEmpty() ||
        entry.name == "." ||
        entry.name == ".." ||
        '/' in entry.name ||
        '\u0000' in entry.name
    ) {
        fail(WasiErrno.IO)
    }
}
