package io.heapy.kwasm.wasi

import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.I64

private val FILE_MUTATION_RIGHTS = WasiRights.FD_WRITE or WasiRights.FD_ALLOCATE or WasiRights.FD_FILESTAT_SET_SIZE
private const val LOOKUP_FLAGS_SYMLINK_FOLLOW = 1
private const val LOOKUP_FLAGS_ALL = LOOKUP_FLAGS_SYMLINK_FOLLOW

internal fun WasiOperations.registerPaths() {
    errno("path_create_directory", I32, I32, I32) { memory, args ->
        val directoryFd = i32(args, 0)
        val pathAddress = ptr(args, 1)
        val pathLength = size(args, 2)
        val path = readGuestPath(memory, pathAddress, pathLength)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_CREATE_DIRECTORY)
        directory.directory.createDirectory(path)
        WasiErrno.SUCCESS
    }

    errno("path_filestat_get", I32, I32, I32, I32, I32) { memory, args ->
        val directoryFd = i32(args, 0)
        val lookupFlags = i32(args, 1)
        val pathAddress = ptr(args, 2)
        val pathLength = size(args, 3)
        val resultAddress = ptr(args, 4)
        validateLookupFlags(lookupFlags)
        val path = readGuestPath(memory, pathAddress, pathLength)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_FILESTAT_GET)
        memory.check(resultAddress, FILESTAT_SIZE)
        val stat = directory.directory.stat(
            path = path,
            followSymlinks = lookupFlags and LOOKUP_FLAGS_SYMLINK_FOLLOW != 0,
        )
        memory.writeFileStat(resultAddress, stat.fileType, stat.attributes)
        WasiErrno.SUCCESS
    }

    errno("path_filestat_set_times", I32, I32, I32, I32, I64, I64, I32) { memory, args ->
        val directoryFd = i32(args, 0)
        val lookupFlags = i32(args, 1)
        val pathAddress = ptr(args, 2)
        val pathLength = size(args, 3)
        val accessTimeNanos = i64(args, 4).toULong()
        val modificationTimeNanos = i64(args, 5).toULong()
        val flags = i32(args, 6)
        validateLookupFlags(lookupFlags)
        validateFileTimes(flags)
        val path = readGuestPath(memory, pathAddress, pathLength)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_FILESTAT_SET_TIMES)
        config.clock.applyFileTimes(flags, accessTimeNanos, modificationTimeNanos) { access, modification ->
            directory.directory.setTimes(
                path = path,
                followSymlinks = lookupFlags and LOOKUP_FLAGS_SYMLINK_FOLLOW != 0,
                accessTimeNanos = access,
                modificationTimeNanos = modification,
            )
        }
        WasiErrno.SUCCESS
    }

    errno("path_link", I32, I32, I32, I32, I32, I32, I32) { memory, args ->
        val sourceDirectoryFd = i32(args, 0)
        val sourceLookupFlags = i32(args, 1)
        val sourcePathAddress = ptr(args, 2)
        val sourcePathLength = size(args, 3)
        val targetDirectoryFd = i32(args, 4)
        val targetPathAddress = ptr(args, 5)
        val targetPathLength = size(args, 6)
        validateLookupFlags(sourceLookupFlags)
        val sourcePath = readGuestPath(memory, sourcePathAddress, sourcePathLength)
        val targetPath = readGuestPath(memory, targetPathAddress, targetPathLength)
        val source = directoryDescriptor(sourceDirectoryFd)
        val target = directoryDescriptor(targetDirectoryFd)
        source.requireRight(WasiRights.PATH_LINK_SOURCE)
        target.requireRight(WasiRights.PATH_LINK_TARGET)
        source.directory.link(
            sourcePath = sourcePath,
            followSourceSymlink =
                sourceLookupFlags and LOOKUP_FLAGS_SYMLINK_FOLLOW != 0,
            targetDirectory = target.directory,
            targetPath = targetPath,
        )
        WasiErrno.SUCCESS
    }

    errno("path_open", I32, I32, I32, I32, I32, I64, I64, I32, I32, body = WasiProcess::pathOpen)

    errno("path_readlink", I32, I32, I32, I32, I32, I32) { memory, args ->
        val directoryFd = i32(args, 0)
        val pathAddress = ptr(args, 1)
        val pathLength = size(args, 2)
        val bufferAddress = ptr(args, 3)
        val bufferLength = size(args, 4)
        val resultAddress = ptr(args, 5)
        val path = readGuestPath(memory, pathAddress, pathLength)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_READLINK)
        memory.check(bufferAddress, bufferLength)
        memory.check(resultAddress, 4)
        val target = directory.directory.readLink(path)
        val copied = memory.writePrefix(bufferAddress, target, bufferLength)
        memory.writeU32(resultAddress, copied.toUInt())
        WasiErrno.SUCCESS
    }

    errno("path_remove_directory", I32, I32, I32) { memory, args ->
        val directoryFd = i32(args, 0)
        val pathAddress = ptr(args, 1)
        val pathLength = size(args, 2)
        val path = readGuestPath(memory, pathAddress, pathLength)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_REMOVE_DIRECTORY)
        directory.directory.removeDirectory(path)
        WasiErrno.SUCCESS
    }

    errno("path_rename", I32, I32, I32, I32, I32, I32) { memory, args ->
        val sourceDirectoryFd = i32(args, 0)
        val sourcePathAddress = ptr(args, 1)
        val sourcePathLength = size(args, 2)
        val targetDirectoryFd = i32(args, 3)
        val targetPathAddress = ptr(args, 4)
        val targetPathLength = size(args, 5)
        val sourcePath = readGuestPath(memory, sourcePathAddress, sourcePathLength)
        val targetPath = readGuestPath(memory, targetPathAddress, targetPathLength)
        val source = directoryDescriptor(sourceDirectoryFd)
        val target = directoryDescriptor(targetDirectoryFd)
        source.requireRight(WasiRights.PATH_RENAME_SOURCE)
        target.requireRight(WasiRights.PATH_RENAME_TARGET)
        source.directory.rename(
            sourcePath = sourcePath,
            targetDirectory = target.directory,
            targetPath = targetPath,
        )
        WasiErrno.SUCCESS
    }

    errno("path_symlink", I32, I32, I32, I32, I32) { memory, args ->
        val targetPathAddress = ptr(args, 0)
        val targetPathLength = size(args, 1)
        val directoryFd = i32(args, 2)
        val linkPathAddress = ptr(args, 3)
        val linkPathLength = size(args, 4)
        val targetPath = readGuestPath(memory, targetPathAddress, targetPathLength)
        val linkPath = readGuestPath(memory, linkPathAddress, linkPathLength)
        requireRelativeSymlinkTarget(targetPath)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_SYMLINK)
        directory.directory.createSymbolicLink(
            targetPath = targetPath,
            linkPath = linkPath,
        )
        WasiErrno.SUCCESS
    }

    errno("path_unlink_file", I32, I32, I32) { memory, args ->
        val directoryFd = i32(args, 0)
        val pathAddress = ptr(args, 1)
        val pathLength = size(args, 2)
        val path = readGuestPath(memory, pathAddress, pathLength)
        val directory = directoryDescriptor(directoryFd)
        directory.requireRight(WasiRights.PATH_UNLINK_FILE)
        directory.directory.unlinkFile(path)
        WasiErrno.SUCCESS
    }
}

private suspend fun WasiProcess.pathOpen(memory: GuestMemory, args: List<Value>): WasiErrno {
    val directoryFd = i32(args, 0)
    val lookupFlags = i32(args, 1)
    val pathAddress = ptr(args, 2)
    val pathLength = size(args, 3)
    val openFlags = i32(args, 4)
    val rightsBase = i64(args, 5).toULong()
    val rightsInheriting = i64(args, 6).toULong()
    val fdFlags = i32(args, 7)
    val resultAddress = ptr(args, 8)
    validateLookupFlags(lookupFlags)
    if (openFlags and WasiOpenFlags.ALL.inv() != 0 || fdFlags and WasiFdFlags.ALL.inv() != 0) {
        fail(WasiErrno.INVAL)
    }
    memory.check(resultAddress, 4)
    val path = readGuestPath(memory, pathAddress, pathLength)

    val directory = directoryDescriptor(directoryFd)
    directory.requireRight(WasiRights.PATH_OPEN)
    if (!directory.rightsInheriting.includesRights(rightsBase) ||
        !directory.rightsInheriting.includesRights(rightsInheriting)
    ) {
        fail(WasiErrno.NOTCAPABLE)
    }

    val create = openFlags and WasiOpenFlags.CREATE != 0
    val truncate = openFlags and WasiOpenFlags.TRUNCATE != 0
    if (create) directory.requireRight(WasiRights.PATH_CREATE_FILE)
    if (truncate) directory.requireRight(WasiRights.PATH_FILESTAT_SET_SIZE)
    if (openFlags and WasiOpenFlags.EXCLUSIVE != 0 && !create) fail(WasiErrno.INVAL)

    val newFd = descriptors.open {
        val opened = directory.directory.open(
            path = path,
            options = WasiPathOpenOptions(
                create = create,
                exclusive = openFlags and WasiOpenFlags.EXCLUSIVE != 0,
                truncate = truncate,
                requireDirectory =
                    openFlags and WasiOpenFlags.DIRECTORY != 0 || path.hasDirectorySuffix(),
                read = rightsBase and WasiRights.FD_READ != 0uL,
                write = rightsBase and FILE_MUTATION_RIGHTS != 0uL,
                followSymlinks = lookupFlags and LOOKUP_FLAGS_SYMLINK_FOLLOW != 0,
            ),
        )
        when (opened) {
            is WasiOpenedFile -> FileDescriptor(
                file = opened.file,
                rightsBase = rightsBase and WasiRights.REGULAR_FILE_DEFAULT,
                rightsInheriting = 0u,
                flags = fdFlags,
            )
            is WasiOpenedDirectory -> {
                if (rightsBase and FILE_MUTATION_RIGHTS != 0uL) {
                    fail(WasiErrno.ISDIR)
                }
                DirectoryDescriptor(
                    directory = opened.directory,
                    preopenName = null,
                    rightsBase = rightsBase and WasiRights.DIRECTORY_DEFAULT,
                    rightsInheriting = rightsInheriting and
                        (WasiRights.DIRECTORY_DEFAULT or WasiRights.REGULAR_FILE_DEFAULT),
                    flags = fdFlags,
                )
            }
        }
    }
    memory.writeU32(resultAddress, newFd.toUInt())
    return WasiErrno.SUCCESS
}

private fun WasiProcess.readGuestPath(
    memory: GuestMemory,
    pathAddress: Long,
    pathLength: Int,
): String {
    if (pathLength > config.limits.maxPathBytes) fail(WasiErrno.NAMETOOLONG)
    return memory.readUtf8(pathAddress, pathLength)
}

private fun WasiProcess.directoryDescriptor(fd: Int): DirectoryDescriptor =
    descriptors[fd] as? DirectoryDescriptor ?: fail(WasiErrno.NOTDIR)

private fun validateLookupFlags(flags: Int) {
    if (flags and LOOKUP_FLAGS_ALL.inv() != 0) fail(WasiErrno.INVAL)
}
