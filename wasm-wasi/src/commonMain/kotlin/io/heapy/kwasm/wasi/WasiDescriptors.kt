package io.heapy.kwasm.wasi

// Preview 1 makes FD_TELL implicit in FD_SEEK. Keep the explicit masks for
// fdstat and snapshots, and compare the effective rights at each operation.
internal fun ULong.includesRights(requested: ULong): Boolean {
    val effective = if (this and WasiRights.FD_SEEK != 0uL) this or WasiRights.FD_TELL else this
    return requested and effective == requested
}

internal sealed class Descriptor(
    val fileType: WasiFileType,
    var rightsBase: ULong,
    var rightsInheriting: ULong = 0u,
    var flags: Int = 0,
) {
    fun requireRight(right: ULong) {
        if (!rightsBase.includesRights(right)) fail(WasiErrno.NOTCAPABLE)
    }

    open suspend fun close() = Unit

    abstract val snapshotKind: WasiSnapshotDescriptorKind

    fun toSnapshot(fd: Int, resourceKey: ByteArray): WasiSnapshotDescriptor =
        WasiSnapshotDescriptor(
            fd = fd,
            kind = snapshotKind,
            rightsBase = rightsBase,
            rightsInheriting = rightsInheriting,
            flags = flags,
            position = (this as? FileDescriptor)?.position ?: 0L,
            preopenName = (this as? DirectoryDescriptor)?.preopenName?.copyOf(),
            resourceKey = resourceKey.copyOf(),
        )
}

internal fun Descriptor.regularFile(): FileDescriptor =
    this as? FileDescriptor
        ?: if (this is DirectoryDescriptor) fail(WasiErrno.ISDIR)
        else fail(WasiErrno.SPIPE)

internal class InputDescriptor(
    val input: WasiInput,
    rightsBase: ULong = STANDARD_INPUT_RIGHTS,
    flags: Int = 0,
) : Descriptor(
    fileType = WasiFileType.CHARACTER_DEVICE,
    rightsBase = rightsBase,
    flags = flags,
) {
    override val snapshotKind: WasiSnapshotDescriptorKind =
        WasiSnapshotDescriptorKind.Input
}

internal class OutputDescriptor(
    val output: WasiOutput,
    rightsBase: ULong = STANDARD_OUTPUT_RIGHTS,
    flags: Int = 0,
) : Descriptor(
    fileType = WasiFileType.CHARACTER_DEVICE,
    rightsBase = rightsBase,
    flags = flags,
) {
    override val snapshotKind: WasiSnapshotDescriptorKind =
        WasiSnapshotDescriptorKind.Output
}

internal class FileDescriptor(
    val file: WasiFileHandle,
    rightsBase: ULong,
    rightsInheriting: ULong,
    flags: Int,
) : Descriptor(
    fileType = WasiFileType.REGULAR_FILE,
    rightsBase = rightsBase,
    rightsInheriting = rightsInheriting,
    flags = flags,
) {
    override val snapshotKind: WasiSnapshotDescriptorKind =
        WasiSnapshotDescriptorKind.File

    var position: Long = 0

    suspend fun read(maximumBytes: Int, offset: Long? = null): ByteArray {
        val start = offset ?: position
        if (start == Long.MAX_VALUE) return ByteArray(0)
        val count = minOf(maximumBytes.toLong(), Long.MAX_VALUE - start).toInt()
        return file.read(start, count).also { bytes ->
            if (bytes.size > count) fail(WasiErrno.IO)
            if (offset == null) position = start + bytes.size
        }
    }

    suspend fun write(memory: GuestMemory, iovec: GuestIovec, offset: Long? = null): Int {
        val start = offset ?: if (flags and WasiFdFlags.APPEND != 0) file.size() else position
        if (start < 0) fail(WasiErrno.IO)
        if (start == Long.MAX_VALUE) fail(WasiErrno.FBIG)
        val count = minOf(iovec.length.toLong(), Long.MAX_VALUE - start).toInt()
        val written = file.write(start, memory.read(iovec.address, count))
        if (written !in 0..count) fail(WasiErrno.IO)
        if (offset == null) position = start + written
        return written
    }

    override suspend fun close() {
        file.close()
    }
}

internal class DirectoryDescriptor(
    val directory: WasiDirectory,
    val preopenName: ByteArray?,
    rightsBase: ULong,
    rightsInheriting: ULong,
    flags: Int = 0,
) : Descriptor(
    fileType = WasiFileType.DIRECTORY,
    rightsBase = rightsBase,
    rightsInheriting = rightsInheriting,
    flags = flags,
) {
    override val snapshotKind: WasiSnapshotDescriptorKind =
        WasiSnapshotDescriptorKind.Directory
}
