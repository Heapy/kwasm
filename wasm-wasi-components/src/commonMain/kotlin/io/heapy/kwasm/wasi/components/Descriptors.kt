package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*

internal fun fsError(errno: WasiErrno): Nothing = throw WasiFileSystemException(errno)

internal fun WasiErrno.label(): String = when (this) {
    WasiErrno.ACCES -> "access"
    WasiErrno.BADF -> "bad-descriptor"
    WasiErrno.EXIST -> "exist"
    WasiErrno.FBIG -> "file-too-large"
    WasiErrno.ILSEQ -> "illegal-byte-sequence"
    WasiErrno.FAULT, WasiErrno.INVAL -> "invalid"
    WasiErrno.ISDIR -> "is-directory"
    WasiErrno.LOOP -> "loop"
    WasiErrno.NAMETOOLONG -> "name-too-long"
    WasiErrno.NOENT -> "no-entry"
    WasiErrno.NOMEM -> "insufficient-memory"
    WasiErrno.NOTDIR -> "not-directory"
    WasiErrno.NOTEMPTY -> "not-empty"
    WasiErrno.NOSYS, WasiErrno.NOTSUP -> "unsupported"
    WasiErrno.OVERFLOW -> "overflow"
    WasiErrno.PERM, WasiErrno.NOTCAPABLE -> "not-permitted"
    WasiErrno.PIPE -> "pipe"
    WasiErrno.ROFS -> "read-only"
    WasiErrno.SPIPE -> "invalid-seek"
    WasiErrno.TOOBIG -> "message-size"
    else -> "io"
}

internal fun WasiFileType.label(): String = when (this) {
    WasiFileType.SOCKET_STREAM, WasiFileType.SOCKET_DGRAM -> "socket"
    else -> name.lowercase().replace('_', '-')
}

internal fun WasiFileType.variant(): ComponentVariant =
    if (this == WasiFileType.UNKNOWN) ComponentVariant("other", option(null)) else ComponentVariant(label())

internal fun WasiFileStat.record(type: Any): ComponentRecord = ComponentRecord(
    "type" to type,
    "link-count" to linkCount.toLong(),
    "size" to size.toLong(),
    "data-access-timestamp" to option(time(accessTimeNanos)),
    "data-modification-timestamp" to option(time(modificationTimeNanos)),
    "status-change-timestamp" to option(time(changeTimeNanos)),
)

/** A stream retains the open file even when the descriptor has been dropped. */
internal class Descriptor(
    val directory: WasiDirectory?,
    val file: WasiFileHandle?,
    val rights: ULong,
    val inheriting: ULong,
    val flags: Set<String>,
    private val released: () -> Unit,
) : ComponentResource {
    val type = if (directory != null) WasiFileType.DIRECTORY else WasiFileType.REGULAR_FILE
    private var references = 1

    fun requireRight(required: ULong) {
        if ((rights and required) != required) fsError(WasiErrno.NOTCAPABLE)
    }

    fun regular(right: ULong): WasiFileHandle {
        val handle = file ?: fsError(WasiErrno.ISDIR)
        requireRight(right)
        return handle
    }

    suspend fun stat(): WasiFileStat {
        requireRight(WasiRights.FD_FILESTAT_GET)
        return directory?.statSelf() ?: checkNotNull(file).stat()
    }

    fun retain() { references++ }

    override suspend fun drop() {
        check(references > 0)
        if (--references == 0) {
            released()
            file?.close()
        }
    }

    fun input(offset: Long, limit: Int): Input {
        val f = regular(WasiRights.FD_READ)
        var pos = offset.checkedOffset()
        retain()
        return Input(WasiInput { n -> f.read(pos, n).also { pos = pos.advance(it.size) } }, limit, ::drop)
    }

    fun output(offset: Long?, limit: Int): Output {
        val f = regular(WasiRights.FD_WRITE)
        var pos = offset?.checkedOffset() ?: 0L
        retain()
        return Output(WasiOutput { data ->
            val start = if (offset == null) f.size() else pos
            f.write(start, data).also { pos = start.advance(it) }
        }, limit, ::drop)
    }
}

internal fun Long.advance(n: Int): Long {
    if (n < 0 || this > Long.MAX_VALUE - n) fsError(WasiErrno.OVERFLOW)
    return this + n
}

internal fun Long.checkedOffset(): Long = if (this < 0) fsError(WasiErrno.OVERFLOW) else this

// The WIT flag covers all directory mutations. Each operation still checks its individual right.
private val directoryMutations = with(WasiRights) {
    PATH_CREATE_DIRECTORY or PATH_CREATE_FILE or PATH_LINK_TARGET or PATH_RENAME_SOURCE or PATH_RENAME_TARGET or
        PATH_FILESTAT_SET_SIZE or PATH_FILESTAT_SET_TIMES or FD_FILESTAT_SET_TIMES or PATH_SYMLINK or
        PATH_REMOVE_DIRECTORY or PATH_UNLINK_FILE
}

internal fun Host.directories(): List<List<Any?>> {
    if (descriptors + config.preopens.size > config.limits.maxDescriptors) throw ComponentTrap("too many preopens")
    return config.preopens.map { preopen ->
        descriptors++
        val flags = buildSet {
            if (preopen.rightsBase and WasiRights.FD_READDIR != 0uL) add("read")
            if (preopen.rightsBase and directoryMutations != 0uL) add("mutate-directory")
        }
        val descriptor = Descriptor(preopen.directory, null, preopen.rightsBase, preopen.rightsInheriting, flags) {
            descriptors--
        }
        listOf(descriptor, preopen.guestPath)
    }
}

private inline fun p2File(action: () -> Any): ComponentVariant = try {
    ok(action())
} catch (error: WasiFileSystemException) {
    err(error.errno.label())
}

internal fun Host.preview2Files(b: WasiBindings) {
    P2FilesystemPreopens(b).getDirectories { directories() }
    P2FilesystemTypes(b).apply {
        descriptorGetType { ok((it as Descriptor).type.label()) }
        descriptorStat { p2File { (it as Descriptor).stat().record(it.type.label()) } }
        descriptorReadViaStream { d, pos -> p2File { (d as Descriptor).input(pos, transferLimit) } }
        descriptorWriteViaStream { d, pos -> p2File { (d as Descriptor).output(pos, transferLimit) } }
        descriptorAppendViaStream { d -> p2File { (d as Descriptor).output(null, transferLimit) } }
        filesystemErrorCode { option(((it as IoFailure).cause as? WasiFileSystemException)?.errno?.label()) }
    }
}
