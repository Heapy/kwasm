package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentRecord
import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.wasi.*

private class DirectoryCursor(private val entries: List<WasiDirectoryEntry>) : ComponentResource {
    private var next = 0

    fun read(): ComponentRecord? {
        val entry = entries.getOrNull(next) ?: return null
        next++
        return ComponentRecord("type" to entry.fileType.label(), "name" to entry.name)
    }
}

internal fun Host.preview2Files(b: WasiBindings) {
    P2FilesystemPreopens(b).getDirectories { directories() }
    P2FilesystemTypes(b).apply {
        sharedFiles(this)
        descriptorReadViaStream { d, pos -> fileOp { (d as Descriptor).input(pos, transferLimit) } }
        descriptorWriteViaStream { d, pos -> fileOp { (d as Descriptor).output(pos, transferLimit) } }
        descriptorAppendViaStream { d -> fileOp { (d as Descriptor).output(null, transferLimit) } }
        descriptorRead { d, length, offset -> fileOp {
            val file = (d as Descriptor).regular(WasiRights.FD_READ)
            val pos = offset.checkedOffset()
            val n = minOf(length.toULong(), transferLimit.toULong()).toInt()
            if (n == 0 && length != 0L) fsError(WasiErrno.TOOBIG)
            val data = file.read(pos, n)
            if (data.size > n) fsError(WasiErrno.IO)
            val end = pos.advance(data.size)
            listOf(data, end >= file.size())
        } }
        descriptorWrite { d, data, offset -> fileOp {
            val file = (d as Descriptor).regular(WasiRights.FD_WRITE)
            val pos = offset.checkedOffset()
            if (data.size > transferLimit) fsError(WasiErrno.TOOBIG)
            pos.advance(data.size)
            val n = file.write(pos, data)
            if (n !in 0..data.size) fsError(WasiErrno.IO)
            n.toLong()
        } }
        descriptorReadDirectory { d -> fileOp {
            val dir = (d as Descriptor).dir(WasiRights.FD_READDIR)
            DirectoryCursor(dir.readEntries())
        } }
        directoryEntryStreamReadDirectoryEntry { ok(option((it as DirectoryCursor).read())) }
        filesystemErrorCode { option(((it as IoFailure).cause as? WasiFileSystemException)?.errno?.label()) }
    }
}
