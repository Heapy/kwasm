package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.wasi.*

private val adviceCodes = listOf("normal", "sequential", "random", "will-need", "dont-need", "no-reuse")
private val ComponentResource.fd get() = this as Descriptor

internal fun Host.preview3Files(b: WasiBindings) {
    P3FilesystemPreopens(b).getDirectories { directories() }
    P3FilesystemTypes(b).apply {
        descriptorGetType { ok(it.fd.type.variant()) }
        descriptorGetFlags { ok(it.fd.flags) }
        descriptorStat { d -> fileOp { d.fd.stat().record(d.fd.type.variant()) } }
        descriptorStatAt { d, flags, name -> fileOp {
            val stat = d.fd.dir(WasiRights.PATH_FILESTAT_GET).stat(path(name), "symlink-follow" in flags)
            stat.attributes.record(stat.fileType.variant())
        } }
        descriptorMetadataHash { d -> fileOp { d.fd.stat().metadata() } }
        descriptorMetadataHashAt { d, flags, name -> fileOp {
            d.fd.dir(WasiRights.PATH_FILESTAT_GET).stat(path(name), "symlink-follow" in flags).attributes.metadata()
        } }
        descriptorIsSameObject { a, b -> a.fd.sameFile(b.fd) }
        descriptorOpenAt { d, paths, name, modes, flags -> fileOp { open(d.fd, paths, name, modes, flags) } }
        descriptorReadDirectory { directoryEntries(it.fd) }
        descriptorReadViaStream { d, offset -> fileInput(d.fd, offset) }
        descriptorWriteViaStream { d, data, offset -> fileOutput(d.fd, data, offset) }
        descriptorAppendViaStream { d, data -> fileOutput(d.fd, data, null) }
        descriptorAdvise { d, offset, length, advice -> fileOp {
            if (d.fd.directory != null) fsError(WasiErrno.BADF)
            if (offset < 0 || length < 0 || offset > Long.MAX_VALUE - length) fsError(WasiErrno.FBIG)
            d.fd.regular(WasiRights.FD_ADVISE).advise(offset, length, adviceCodes.indexOf(advice))
        } }
        descriptorSync { d -> fileOp { d.fd.regular(WasiRights.FD_SYNC).sync(false) } }
        descriptorSyncData { d -> fileOp { d.fd.regular(WasiRights.FD_DATASYNC).sync(true) } }
        descriptorSetSize { d, size -> fileOp {
            if (size < 0) fsError(WasiErrno.FBIG)
            if ("write" !in d.fd.flags) fsError(WasiErrno.BADF)
            d.fd.regular(WasiRights.FD_FILESTAT_SET_SIZE).setSize(size)
        } }
        descriptorSetTimes { d, access, modify -> fileOp {
            val atime = timestamp(access)
            val mtime = timestamp(modify)
            if (d.fd.directory != null) d.fd.dir(WasiRights.FD_FILESTAT_SET_TIMES, true).setTimesSelf(atime, mtime)
            else d.fd.regular(WasiRights.FD_FILESTAT_SET_TIMES).setTimes(atime, mtime)
        } }
        descriptorSetTimesAt { d, flags, name, access, modify -> fileOp {
            d.fd.dir(WasiRights.PATH_FILESTAT_SET_TIMES, true)
                .setTimes(path(name), "symlink-follow" in flags, timestamp(access), timestamp(modify))
        } }
        descriptorCreateDirectoryAt { d, name -> fileOp {
            val dir = d.fd.dir(WasiRights.PATH_CREATE_DIRECTORY, true)
            if (name.trimEnd('/') == ".") fsError(WasiErrno.EXIST)
            dir.createDirectory(path(name))
        } }
        descriptorRemoveDirectoryAt { d, name -> fileOp {
            val dir = d.fd.dir(WasiRights.PATH_REMOVE_DIRECTORY, true)
            if (name.endsWith('/')) dir.stat(path(name), followSymlinks = true)
            dir.removeDirectory(path(name))
        } }
        descriptorUnlinkFileAt { d, name -> fileOp {
            val dir = d.fd.dir(WasiRights.PATH_UNLINK_FILE, true)
            if (name.trimEnd('/') == ".") fsError(WasiErrno.ISDIR)
            dir.unlinkFile(path(name))
        } }
        descriptorLinkAt { d, flags, source, target, dest -> fileOp {
            d.fd.dir(WasiRights.PATH_LINK_SOURCE)
                .link(path(source), "symlink-follow" in flags, target.fd.dir(WasiRights.PATH_LINK_TARGET, true), path(dest))
        } }
        descriptorRenameAt { d, source, target, dest -> fileOp {
            d.fd.dir(WasiRights.PATH_RENAME_SOURCE, true)
                .rename(path(source), target.fd.dir(WasiRights.PATH_RENAME_TARGET, true), path(dest))
        } }
        descriptorSymlinkAt { d, source, dest -> fileOp {
            d.fd.dir(WasiRights.PATH_SYMLINK, true).createSymbolicLink(path(source, target = true), path(dest))
        } }
        descriptorReadlinkAt { d, name -> fileOp {
            val bytes = d.fd.dir(WasiRights.PATH_READLINK).readLink(path(name))
            val text = try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                fsError(WasiErrno.ILSEQ)
            }
            path(text, target = true)
        } }
    }
}
