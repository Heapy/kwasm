package io.heapy.kwasm.wasi

import io.heapy.kwasm.HostImport
import io.heapy.kwasm.HostRestoreTarget
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.I64
import kotlin.jvm.JvmInline

internal fun WasiOperations.registerVectorIo() {
    for (operation in VectorOperation.entries) {
        val parameters = if (operation.positioned) arrayOf(I32, I32, I32, I64, I32) else arrayOf(I32, I32, I32, I32)
        errno(operation.nameInWasi, *parameters) { memory, args ->
            vectorIo.transfer(operation, memory, args)
        }
    }
}

/** The little-endian preview1 iovec is already a packed address and length. */
@JvmInline
internal value class GuestIovec(val bits: Long) {
    val address: Long get() = bits and 0xffff_ffffL
    val length: Int get() = (bits ushr 32).toInt()
}

internal enum class VectorOperation(val nameInWasi: String, val write: Boolean, val positioned: Boolean) {
    Read("fd_read", write = false, positioned = false),
    Write("fd_write", write = true, positioned = false),
    Pread("fd_pread", write = false, positioned = true),
    Pwrite("fd_pwrite", write = true, positioned = true);

    val rights: ULong
        get() = (if (write) WasiRights.FD_WRITE else WasiRights.FD_READ) or
            (if (positioned) WasiRights.FD_SEEK else 0uL)
}

/**
 * A completed vector always transferred its full length. A short transfer
 * returns immediately, so only the index and the original vectors must travel.
 * A read may already have overwritten the guest's iovec table.
 */
internal class WasiTransfer(
    val operation: VectorOperation,
    val vectors: LongArray,
    var next: Int = 0,
) {
    private fun prefixLength(): Long {
        var prefix = 0L
        for (index in 0 until next) prefix += GuestIovec(vectors[index]).length
        return prefix
    }

    fun validateReplay(
        target: HostRestoreTarget,
        binding: HostImport?,
        descriptors: List<WasiSnapshotDescriptor>,
        limits: WasiLimits,
    ) {
        val pending = target.pendingImport
        if (pending == null || binding == null || target.instance.imports.functions[pending.functionIndex] !== binding) {
            throw SnapshotStateException("WASI transfer requires a pending ${operation.nameInWasi} binding")
        }
        val args = pending.arguments
        val fd = i32(args, 0)
        val descriptor = descriptors.firstOrNull { it.fd == fd }
            ?: throw SnapshotFormatException("WASI transfer has no matching descriptor")
        val stream = if (operation.write) WasiSnapshotDescriptorKind.Output else WasiSnapshotDescriptorKind.Input
        if (!descriptor.rightsBase.includesRights(operation.rights) ||
            descriptor.kind != WasiSnapshotDescriptorKind.File && (operation.positioned || descriptor.kind != stream)
        ) {
            throw SnapshotFormatException("WASI descriptor ${descriptor.fd} cannot perform ${operation.nameInWasi}")
        }
        if (vectors.size != i32(args, 2) || next !in vectors.indices || GuestIovec(vectors[next]).length <= 0) {
            throw SnapshotFormatException("WASI transfer does not match the pending vector count or index")
        }
        val size = target.memoryByteSize(0)
        fun checkRange(address: Long, length: Int) {
            if (address + length > size) throw SnapshotFormatException("WASI transfer exceeds restored memory")
        }
        checkRange(ptr(args, 1), vectors.size * 8)
        checkRange(ptr(args, args.lastIndex), 4)
        vectors.validate(limits, ::checkRange) { reason ->
            throw SnapshotFormatException("WASI transfer length is invalid ($reason)")
        }
        if (operation.positioned && i64(args, 3) !in 0L..(Long.MAX_VALUE - prefixLength())) {
            throw SnapshotFormatException("WASI transfer offset overflow")
        }
    }

    suspend fun perform(
        memory: GuestMemory,
        descriptor: Descriptor,
        start: Long?,
        resultAddress: Long,
    ): WasiErrno {
        if (descriptor is SocketDescriptor) {
            return descriptor.transfer(memory, vectors, operation.write, resultAddress)
        }
        var total = prefixLength()
        for (index in next until vectors.size) {
            val vector = GuestIovec(vectors[index])
            if (vector.length == 0) continue
            next = index
            val count = try {
                val offset = start?.let { checkedAdd(it, total) }
                if (operation.write) {
                    val written = when (descriptor) {
                        is OutputDescriptor -> descriptor.output.write(memory.read(vector.address, vector.length))
                        is FileDescriptor -> descriptor.write(memory, vector, offset)
                        is DirectoryDescriptor -> fail(WasiErrno.ISDIR)
                        is InputDescriptor -> fail(WasiErrno.BADF)
                        is SocketDescriptor -> error("socket write must be a single message")
                    }
                    if (written !in 0..vector.length) fail(WasiErrno.IO)
                    written
                } else {
                    val bytes = when (descriptor) {
                        is InputDescriptor -> descriptor.input.read(vector.length)
                        is FileDescriptor -> descriptor.read(vector.length, offset)
                        is DirectoryDescriptor -> fail(WasiErrno.ISDIR)
                        is OutputDescriptor -> fail(WasiErrno.BADF)
                        is SocketDescriptor -> error("socket read must be a single message")
                    }
                    if (bytes.size > vector.length) fail(WasiErrno.IO)
                    memory.write(vector.address, bytes)
                    bytes.size
                }
            } catch (failure: WasiFileSystemException) {
                if (total == 0L) throw failure
                break
            }
            total += count
            if (count < vector.length) break
        }
        memory.writeU32(resultAddress, total.toUInt())
        return WasiErrno.SUCCESS
    }
}

private inline fun LongArray.validate(
    limits: WasiLimits,
    checkRange: (Long, Int) -> Unit,
    reject: (WasiErrno) -> Nothing,
) {
    var capacity = 0L
    for (bits in this) {
        val vector = GuestIovec(bits)
        capacity += vector.length
        if (vector.length < 0 || capacity > UInt.MAX_VALUE.toLong()) reject(WasiErrno.OVERFLOW)
        checkRange(vector.address, vector.length)
    }
    if (capacity > limits.maxTransferBytes) reject(WasiErrno.TOOBIG)
}

internal class WasiVectorIo(
    private val descriptors: WasiDescriptorTable,
    private val limits: WasiLimits,
) {
    private var replay: HostRestoreTarget? = null

    var pending: WasiTransfer? = null
        private set
        get() {
            // A listener can abort resumption before this host import is entered.
            if (replay?.isImportPending == false) {
                replay = null
                field = null
            }
            return field
        }

    fun restore(transfer: WasiTransfer, target: HostRestoreTarget) {
        pending = transfer
        replay = target
    }

    fun vectors(memory: GuestMemory, args: List<Value>): LongArray {
        val count = size(args, 2)
        if (count > limits.maxIovecs) fail(WasiErrno.INVAL)
        val address = ptr(args, 1)
        memory.check(address, checkedProduct(count, 8))
        val vectors = LongArray(count) { index -> memory.readU64(address + index * 8L).toLong() }
        vectors.validate(limits, memory::check, ::fail)
        return vectors
    }

    suspend fun transfer(operation: VectorOperation, memory: GuestMemory, args: List<Value>): WasiErrno {
        val descriptor = descriptors[i32(args, 0)]
        descriptor.requireRight(operation.rights)
        if (operation.positioned) descriptor.regularFile()
        val transfer = pending ?: WasiTransfer(operation, vectors(memory, args))
        val start = if (operation.positioned) signedFileSize(i64(args, 3).toULong(), WasiErrno.OVERFLOW) else null
        val resultAddress = ptr(args, args.lastIndex)
        memory.check(resultAddress, 4)
        replay = null
        pending = transfer
        try {
            return transfer.perform(memory, descriptor, start, resultAddress)
        } finally {
            pending = null
        }
    }
}
