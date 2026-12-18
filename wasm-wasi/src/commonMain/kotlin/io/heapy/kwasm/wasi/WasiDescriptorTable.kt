package io.heapy.kwasm.wasi

import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.SnapshotStateException
import kotlinx.coroutines.CancellationException

private const val FIRST_PREOPEN_FD = 3

internal class WasiDescriptorTable(config: WasiConfig) {
    private var descriptors = linkedMapOf<Int, Descriptor>()
    private var pristine = true

    init {
        descriptors[0] = InputDescriptor(config.standardInput)
        descriptors[1] = OutputDescriptor(config.standardOutput)
        descriptors[2] = OutputDescriptor(config.standardError)
        config.preopens.forEachIndexed { index, preopen ->
            descriptors[index + FIRST_PREOPEN_FD] = DirectoryDescriptor(
                directory = preopen.directory,
                preopenName = preopen.guestPath.encodeToByteArray(),
                rightsBase = preopen.rightsBase,
                rightsInheriting = preopen.rightsInheriting,
            )
        }
    }

    fun getOrNull(fd: Int): Descriptor? = descriptors[fd]

    fun add(descriptor: Descriptor): Int {
        val fd = allocateFd()
        descriptors[fd] = descriptor
        pristine = false
        return fd
    }

    suspend fun close(fd: Int) {
        val descriptor = this[fd]
        // A parked close replays on the destination. Keep the handle visible until it returns.
        try {
            descriptor.close()
        } catch (failure: Throwable) {
            // Cancellation may precede the backend's first opportunity to close.
            if (failure !is CancellationException) remove(fd)
            throw failure
        }
        remove(fd)
    }

    suspend fun closeAll(): Throwable? {
        var first: Throwable? = null
        for (descriptor in descriptors.values) {
            if (descriptor !is FileDescriptor) continue
            try {
                descriptor.close()
            } catch (failure: Throwable) {
                if (first == null) first = failure else first.addSuppressed(failure)
            }
        }
        descriptors.clear()
        return first
    }

    suspend fun renumber(
        from: Int,
        to: Int,
    ): WasiErrno {
        val source = this[from]
        val target = this[to]
        if (from == to) return WasiErrno.SUCCESS
        target.close()
        remove(from)
        descriptors[to] = source
        return WasiErrno.SUCCESS
    }

    fun setFlags(
        fd: Int,
        flags: Int,
    ): WasiErrno {
        if (flags and WasiFdFlags.ALL.inv() != 0) fail(WasiErrno.INVAL)
        val descriptor = this[fd]
        descriptor.requireRight(WasiRights.FD_FDSTAT_SET_FLAGS)
        if (descriptor.flags != flags) pristine = false
        descriptor.flags = flags
        return WasiErrno.SUCCESS
    }

    fun setRights(
        fd: Int,
        rightsBase: ULong,
        rightsInheriting: ULong,
    ): WasiErrno {
        val descriptor = this[fd]
        if (!descriptor.rightsBase.includesRights(rightsBase) ||
            !descriptor.rightsInheriting.includesRights(rightsInheriting)
        ) {
            fail(WasiErrno.NOTCAPABLE)
        }
        if (descriptor.rightsBase != rightsBase || descriptor.rightsInheriting != rightsInheriting) {
            pristine = false
        }
        descriptor.rightsBase = rightsBase
        descriptor.rightsInheriting = rightsInheriting
        return WasiErrno.SUCCESS
    }

    operator fun get(fd: Int): Descriptor =
        descriptors[fd] ?: fail(WasiErrno.BADF)

    // Everything below nextFd (from FIRST_PREOPEN_FD) is occupied, except
    // possibly one released slot. The initial scan also covers preopens and
    // restored descriptors, without ever indexing an array by a sparse fd.
    private var nextFd = FIRST_PREOPEN_FD
    private var releasedFd = -1

    private fun remove(fd: Int) {
        descriptors.remove(fd) ?: fail(WasiErrno.BADF)
        if (fd >= FIRST_PREOPEN_FD && fd < nextFd) {
            if (releasedFd < 0) {
                releasedFd = fd
            } else {
                // Keep the first gap and resume scanning at the second one.
                nextFd = maxOf(fd, releasedFd)
                releasedFd = minOf(fd, releasedFd)
            }
        }
        pristine = false
    }

    private fun allocateFd(): Int {
        if (releasedFd >= 0) {
            val fd = releasedFd
            releasedFd = -1
            return fd
        }
        var fd = nextFd
        while (descriptors.containsKey(fd)) {
            if (fd == Int.MAX_VALUE) fail(WasiErrno.MFILE)
            fd++
        }
        nextFd = if (fd == Int.MAX_VALUE) fd else fd + 1
        return fd
    }

    fun capture(hooks: HostSnapshotHooks?): List<WasiSnapshotDescriptor> {
        if (descriptors.isEmpty()) {
            return emptyList()
        }
        val resourceHooks = hooks as? WasiSnapshotResourceHooks
            ?: throw SnapshotStateException(
                "WASI descriptor state for open descriptors " +
                    descriptors.keys.sorted().joinToString { "fd $it" } +
                    " requires SnapshotHooks that also implement " +
                    "WasiSnapshotResourceHooks",
            )
        val missing = mutableListOf<String>()
        val snapshots = descriptors.entries
            .sortedBy { it.key }
            .mapNotNull { (fd, descriptor) ->
                val key =
                    when (descriptor) {
                        is InputDescriptor ->
                            resourceHooks.externalizeInput(fd, descriptor.input)
                        is OutputDescriptor ->
                            resourceHooks.externalizeOutput(fd, descriptor.output)
                        is DirectoryDescriptor ->
                            resourceHooks.externalizeDirectory(fd, descriptor.directory)
                        is FileDescriptor ->
                            resourceHooks.externalizeFile(fd, descriptor.file)
                    }
                if (key == null) {
                    missing += "fd $fd (${descriptor.snapshotKind.displayName})"
                    null
                } else {
                    descriptor.toSnapshot(fd, key)
                }
            }
        if (missing.isNotEmpty()) {
            throw SnapshotStateException(
                "WASI resources were declined by WasiSnapshotResourceHooks: " +
                    missing.joinToString(),
            )
        }
        return snapshots
    }

    fun requirePristine() {
        if (!pristine) {
            throw SnapshotStateException(
                "target WASI descriptor table is not pristine; restore into a newly " +
                    "created WasiPreview1 to avoid leaking or replacing live resources",
            )
        }
    }

    fun prepareRestore(
        snapshots: List<WasiSnapshotDescriptor>,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore {
        if (snapshots.isEmpty()) {
            return HostSnapshotRestore {
                descriptors.clear()
                pristine = false
            }
        }
        val resourceHooks = hooks as? WasiSnapshotResourceHooks
            ?: throw SnapshotStateException(
                "restoring WASI descriptor state requires SnapshotHooks that also " +
                    "implement WasiSnapshotResourceHooks",
            )
        val missing = mutableListOf<String>()
        val restored = linkedMapOf<Int, Descriptor>()
        snapshots.forEach { snapshot ->
            val descriptor: Descriptor? =
                when (snapshot.kind) {
                    WasiSnapshotDescriptorKind.Input ->
                        resourceHooks.rehydrateInput(
                            snapshot.fd,
                            snapshot.resourceKey.copyOf(),
                        )?.let { input ->
                            InputDescriptor(
                                input = input,
                                rightsBase = snapshot.rightsBase,
                                flags = snapshot.flags,
                            )
                        }
                    WasiSnapshotDescriptorKind.Output ->
                        resourceHooks.rehydrateOutput(
                            snapshot.fd,
                            snapshot.resourceKey.copyOf(),
                        )?.let { output ->
                            OutputDescriptor(
                                output = output,
                                rightsBase = snapshot.rightsBase,
                                flags = snapshot.flags,
                            )
                        }
                    WasiSnapshotDescriptorKind.Directory ->
                        resourceHooks.rehydrateDirectory(
                            snapshot.fd,
                            snapshot.resourceKey.copyOf(),
                        )?.let { directory ->
                            DirectoryDescriptor(
                                directory = directory,
                                preopenName = snapshot.preopenName?.copyOf(),
                                rightsBase = snapshot.rightsBase,
                                rightsInheriting = snapshot.rightsInheriting,
                                flags = snapshot.flags,
                            )
                        }
                    WasiSnapshotDescriptorKind.File ->
                        resourceHooks.rehydrateFile(
                            snapshot.fd,
                            snapshot.resourceKey.copyOf(),
                        )?.let { file ->
                            FileDescriptor(
                                file = file,
                                rightsBase = snapshot.rightsBase,
                                rightsInheriting = snapshot.rightsInheriting,
                                flags = snapshot.flags,
                            ).also { it.position = snapshot.position }
                        }
                }
            if (descriptor == null) {
                missing += "fd ${snapshot.fd} (${snapshot.kind.displayName})"
            } else {
                restored[snapshot.fd] = descriptor
            }
        }
        if (missing.isNotEmpty()) {
            throw SnapshotStateException(
                "WASI resources could not be rehydrated by WasiSnapshotResourceHooks: " +
                    missing.joinToString(),
            )
        }
        return HostSnapshotRestore {
            descriptors = restored
            pristine = false
        }
    }
}
