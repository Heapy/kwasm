package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*

internal fun fileFailure(error: Exception): ComponentVariant =
    err(ComponentVariant((error as? WasiFileSystemException)?.errno?.label() ?: "io"))

internal inline fun SharedFileBindings.fileOp(block: () -> Any): ComponentVariant = try {
    ok(block())
} catch (error: WasiFileSystemException) {
    if (this is P2FilesystemTypes) err(error.errno.label()) else fileFailure(error)
}

internal fun Host.path(path: String, target: Boolean = false): String {
    if (path.isEmpty()) fsError(WasiErrno.NOENT)
    if (path.length > config.limits.maxPathBytes || path.encodeToByteArray().size > config.limits.maxPathBytes) {
        fsError(WasiErrno.NAMETOOLONG)
    }
    if ('\u0000' in path) fsError(WasiErrno.INVAL)
    if (path.startsWith('/')) fsError(WasiErrno.NOTCAPABLE)
    // The directory backend also confines the live resolution of any symlink.
    if (!target) {
        var depth = 0
        for (part in path.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (--depth < 0) fsError(WasiErrno.NOTCAPABLE)
            else -> depth++
        }
    }
    return path
}

internal fun Descriptor.dir(right: ULong, mutate: Boolean = false): WasiDirectory {
    val directory = directory ?: fsError(WasiErrno.NOTDIR)
    if (mutate && "mutate-directory" !in flags) fsError(WasiErrno.ROFS)
    requireRight(right)
    return directory
}

internal suspend fun Host.open(
    base: Descriptor, pathFlags: Set<String>, name: String, open: Set<String>, requested: Set<String>,
): Descriptor {
    val create = "create" in open
    val truncate = "truncate" in open
    val write = "write" in requested || create || truncate
    val read = "read" in requested || "write" !in requested
    val mutate = "mutate-directory" in requested
    val directory = base.dir(WasiRights.PATH_OPEN, write || mutate)
    if (create) base.requireRight(WasiRights.PATH_CREATE_FILE)
    if (truncate) base.requireRight(WasiRights.PATH_FILESTAT_SET_SIZE)
    if (write && base.inheriting and WasiRights.FD_WRITE == 0uL) fsError(WasiErrno.NOTCAPABLE)
    if (read && base.inheriting and (WasiRights.FD_READ or WasiRights.FD_READDIR) == 0uL) fsError(WasiErrno.NOTCAPABLE)
    if (requested.any { it.endsWith("-sync") }) fsError(WasiErrno.NOTSUP)
    if (mutate && (write || create)) fsError(WasiErrno.INVAL)
    if (descriptors >= config.limits.maxDescriptors) fsError(WasiErrno.MFILE)
    val opts = WasiPathOpenOptions(
        create = create,
        exclusive = create && "exclusive" in open,
        truncate = truncate,
        requireDirectory = "directory" in open || mutate || name.endsWith('/') || name.endsWith("/."),
        read = read,
        write = write,
        followSymlinks = "symlink-follow" in pathFlags,
    )
    descriptors++
    try {
        val result = directory.open(path(name), opts)
        val flags = buildSet {
            if (read) add("read")
            if (write) add("write")
            if (mutate) add("mutate-directory")
        }
        return when (result) {
            is WasiOpenedFile -> {
                var rights = base.inheriting and WasiRights.REGULAR_FILE_DEFAULT
                if (!read) rights = rights and WasiRights.FD_READ.inv()
                if (!write) rights = rights and (
                    WasiRights.FD_WRITE or WasiRights.FD_FILESTAT_SET_SIZE or WasiRights.FD_FILESTAT_SET_TIMES
                ).inv()
                Descriptor(null, result.file, rights, 0u, flags) { descriptors-- }
            }
            is WasiOpenedDirectory -> {
                if (write) fsError(WasiErrno.ISDIR)
                val permitted = base.inheriting and WasiRights.DIRECTORY_DEFAULT
                Descriptor(result.directory, null, permitted, base.inheriting, flags) { descriptors-- }
            }
        }
    } catch (failure: Throwable) {
        descriptors--
        throw failure
    }
}

internal fun Host.timestamp(value: ComponentVariant): ULong? = when (value.case) {
    "no-change" -> null
    "now" -> now(0)
    "timestamp" -> {
        val data = value.value as ComponentRecord
        val s = data["seconds"] as Long
        val ns = data["nanoseconds"] as Int
        if (s < 0 || ns !in 0..999_999_999 || s.toULong() > (ULong.MAX_VALUE - ns.toULong()) / 1_000_000_000uL) {
            fsError(WasiErrno.OVERFLOW)
        }
        s.toULong() * 1_000_000_000uL + ns.toULong()
    }
    else -> fsError(WasiErrno.INVAL)
}

internal fun WasiFileStat.metadata(): ComponentRecord {
    // Metadata fingerprints are change detectors. Include both filesystem identity and content metadata.
    val low = (size xor inode.rotateLeft(17) xor modificationTimeNanos.rotateLeft(37)) * 0x9e3779b97f4a7c15uL
    val high = (deviceId xor changeTimeNanos xor low.rotateLeft(29) xor linkCount) * 0xbf58476d1ce4e5b9uL
    return ComponentRecord("lower" to low.toLong(), "upper" to high.toLong())
}

internal suspend fun Descriptor.sync(dataOnly: Boolean) {
    if ("write" !in flags) return
    regular(if (dataOnly) WasiRights.FD_DATASYNC else WasiRights.FD_SYNC).sync(dataOnly)
}

internal suspend fun Descriptor.sameFile(other: Descriptor): Boolean {
    if (this === other || directory != null && directory === other.directory || file != null && file === other.file) return true
    if ((directory ?: file)?.inodeNamespace !== (other.directory ?: other.file)?.inodeNamespace) return false
    return try {
        val a = stat()
        val b = other.stat()
        type == other.type && a.inode != 0uL && a.inode == b.inode && a.deviceId == b.deviceId
    } catch (_: WasiFileSystemException) {
        false
    }
}

internal fun Host.directoryEntries(d: Descriptor): List<Any?> {
    d.retain()
    var entries: List<WasiDirectoryEntry>? = null
    var index = 0
    return ReadOperation(::fileFailure, d::drop) { maximum ->
        val data = entries ?: d.dir(WasiRights.FD_READDIR).readEntries().also { entries = it }
        if (index == data.size) null
        else List(minOf(maximum, data.size - index)) {
            val item = data[index++]
            ComponentRecord("type" to item.fileType.variant(), "name" to item.name)
        }
    }.pair()
}

internal fun Host.fileInput(d: Descriptor, offset: Long): List<Any?> {
    d.retain()
    var pos = offset
    return readBytes(WasiInput { length ->
        if (pos < 0) fsError(WasiErrno.INVAL)
        if ("read" !in d.flags) fsError(WasiErrno.BADF)
        d.regular(WasiRights.FD_READ).read(pos, length).also { pos = pos.advance(it.size) }
    }, ::fileFailure, d::drop)
}

internal suspend fun Host.fileOutput(d: Descriptor, data: ComponentStream, offset: Long?): ComponentFuture {
    d.retain()
    var pos = offset ?: 0L
    return writeBytes(data, WasiOutput { bytes ->
        if (pos < 0) fsError(WasiErrno.INVAL)
        if ("write" !in d.flags) fsError(WasiErrno.BADF)
        val file = d.regular(WasiRights.FD_WRITE)
        val start = if (offset == null) file.size() else pos
        file.write(start, bytes).also { pos = start.advance(it) }
    }, ::fileFailure, d::drop)
}
