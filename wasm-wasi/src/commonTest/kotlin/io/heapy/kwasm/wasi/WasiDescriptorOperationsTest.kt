package io.heapy.kwasm.wasi

import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class WasiDescriptorOperationsTest {
    @Test
    fun byteLimitsPreserveCompletedVectorsAndRejectExcessGrowth() {
        val fs = InMemoryFileSystem.withFileSizeLimit(maxFileBytes = 2)
        fs.writeFile("f", byteArrayOf())
        val output = BufferWasiOutput.bounded(maxBytes = 2)
        val memory = vectorMemory()
        val wasi = WasiPreview1(
            WasiConfig(preopens = listOf(WasiPreopen("/", fs.root)), standardOutput = output),
        )
        wasi.attach(memory)
        val rights = WasiRights.FD_WRITE or WasiRights.FD_TELL or WasiRights.FD_ALLOCATE or
            WasiRights.FD_FILESTAT_SET_SIZE
        val fd = openFile(wasi, memory, "f", rights)
        for (target in listOf(1, fd)) {
            assertEquals(0, call(wasi, "fd_write", i32(target), i32(0), i32(3), i32(32)))
            assertEquals(2u, memory.u32(32))
            memory.store(32, ByteArray(4) { 0x55 })
            assertEquals(WasiErrno.FBIG.code, call(wasi, "fd_write", i32(target), i32(16), i32(1), i32(32)))
            assertEquals(0x55555555u, memory.u32(32))
        }
        assertEquals(WasiErrno.FBIG.code, call(wasi, "fd_allocate", i32(fd), i64(1), i64(2)))
        assertEquals(WasiErrno.FBIG.code, call(wasi, "fd_filestat_set_size", i32(fd), i64(3)))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(48)))
        assertEquals(2uL, memory.u64(48))
        assertEquals("xy", output.text())
        assertEquals("xy", fs.readFile("f").decodeToString())
    }

    @Test
    fun descriptorMetadataPositionedIoMutationAndRenumberUsePreview1Layouts() {
        val fileSystem = InMemoryFileSystem()
        fileSystem.writeFile("file.txt", "hello".encodeToByteArray())
        fileSystem.writeFile("target.txt", "discard".encodeToByteArray())
        val memory = memory()
        val wasi = WasiPreview1(
            WasiConfig(
                preopens = listOf(WasiPreopen("/", fileSystem.root)),
                clock = FixedWasiClock(realtimeNanos = 999u),
            ),
        )
        wasi.attach(memory)

        val rights =
            WasiRights.FD_READ or WasiRights.FD_WRITE or WasiRights.FD_SEEK or
                WasiRights.FD_TELL or WasiRights.FD_ADVISE or WasiRights.FD_SYNC or
                WasiRights.FD_DATASYNC or
                WasiRights.FD_ALLOCATE or WasiRights.FD_FDSTAT_SET_FLAGS or
                WasiRights.FD_FILESTAT_GET or WasiRights.FD_FILESTAT_SET_SIZE or
                WasiRights.FD_FILESTAT_SET_TIMES
        val fd = openFile(wasi, memory, "file.txt", rights)

        assertEquals(0, call(wasi, "fd_filestat_get", i32(fd), i32(512)))
        assertEquals(WasiFileType.REGULAR_FILE.code, memory.loadByte(528))
        assertEquals(1uL, memory.u64(536))
        assertEquals(5uL, memory.u64(544))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(600)))
        assertEquals(0uL, memory.u64(600))

        memory.store(700, "XY".encodeToByteArray())
        memory.iovec(address = 640, buffer = 700, length = 2)
        assertEquals(
            0,
            call(wasi, "fd_pwrite", i32(fd), i32(640), i32(1), i64(1), i32(608)),
        )
        assertEquals(2u, memory.u32(608))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(600)))
        assertEquals(0uL, memory.u64(600))

        memory.iovec(address = 648, buffer = 720, length = 2)
        memory.iovec(address = 656, buffer = 722, length = 3)
        assertEquals(
            0,
            call(wasi, "fd_pread", i32(fd), i32(648), i32(2), i64(0), i32(612)),
        )
        assertEquals(5u, memory.u32(612))
        assertContentEquals("hXYlo".encodeToByteArray(), memory.load(720, 5))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(600)))
        assertEquals(0uL, memory.u64(600))

        assertEquals(
            0,
            call(wasi, "fd_fdstat_set_flags", i32(fd), i32(WasiFdFlags.APPEND)),
        )
        memory.store(740, "!".encodeToByteArray())
        memory.iovec(address = 664, buffer = 740, length = 1)
        assertEquals(0, call(wasi, "fd_write", i32(fd), i32(664), i32(1), i32(616)))
        assertContentEquals("hXYlo!".encodeToByteArray(), fileSystem.readFile("file.txt"))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(600)))
        assertEquals(6uL, memory.u64(600))

        assertEquals(0, call(wasi, "fd_filestat_set_size", i32(fd), i64(4)))
        assertContentEquals("hXYl".encodeToByteArray(), fileSystem.readFile("file.txt"))
        assertEquals(0, call(wasi, "fd_allocate", i32(fd), i64(10), i64(2)))
        assertEquals(12, fileSystem.readFile("file.txt").size)
        assertEquals(0, call(wasi, "fd_advise", i32(fd), i64(2), i64(4), i32(0)))
        assertEquals(0, call(wasi, "fd_datasync", i32(fd)))
        assertEquals(0, call(wasi, "fd_sync", i32(fd)))
        assertEquals(
            WasiErrno.INVAL.code,
            call(wasi, "fd_advise", i32(fd), i64(0), i64(0), i32(6)),
        )

        assertEquals(
            0,
            call(wasi, "fd_filestat_set_times", i32(fd), i64(111), i64(222), i32(5)),
        )
        assertEquals(0, call(wasi, "fd_filestat_get", i32(fd), i32(512)))
        assertEquals(111uL, memory.u64(552))
        assertEquals(222uL, memory.u64(560))
        assertEquals(
            0,
            call(wasi, "fd_filestat_set_times", i32(fd), i64(0), i64(0), i32(10)),
        )
        assertEquals(0, call(wasi, "fd_filestat_get", i32(fd), i32(512)))
        assertEquals(999uL, memory.u64(552))
        assertEquals(999uL, memory.u64(560))
        assertEquals(
            WasiErrno.INVAL.code,
            call(wasi, "fd_filestat_set_times", i32(fd), i64(1), i64(2), i32(3)),
        )

        assertEquals(
            0,
            call(wasi, "fd_filestat_set_times", i32(3), i64(333), i64(444), i32(5)),
        )
        assertEquals(0, call(wasi, "fd_filestat_get", i32(3), i32(576)))
        assertEquals(WasiFileType.DIRECTORY.code, memory.loadByte(592))
        assertEquals(333uL, memory.u64(616))
        assertEquals(444uL, memory.u64(624))

        val targetFd = openFile(wasi, memory, "target.txt", rights)
        assertEquals(
            WasiErrno.BADF.code,
            call(wasi, "fd_renumber", i32(fd), i32(1234)),
        )
        assertEquals(0, call(wasi, "fd_renumber", i32(fd), i32(targetFd)))
        assertEquals(
            WasiErrno.BADF.code,
            call(wasi, "fd_filestat_get", i32(fd), i32(512)),
        )
        assertEquals(0, call(wasi, "fd_filestat_get", i32(targetFd), i32(512)))
        assertEquals(12uL, memory.u64(544))

        val reducedRights = rights and WasiRights.FD_WRITE.inv()
        assertEquals(
            0,
            call(
                wasi,
                "fd_fdstat_set_rights",
                i32(targetFd),
                i64(reducedRights.toLong()),
                i64(0),
            ),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_write", i32(targetFd), i32(664), i32(1), i32(616)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(
                wasi,
                "fd_fdstat_set_rights",
                i32(targetFd),
                i64(rights.toLong()),
                i64(0),
            ),
        )
    }

    @Test
    fun descriptorOperationsValidateRightsKindsFlagsAndUnsignedRanges() {
        val fileSystem = InMemoryFileSystem()
        fileSystem.writeFile("file.txt", byteArrayOf(1, 2, 3))
        val memory = memory()
        val wasi = WasiPreview1(
            WasiConfig(preopens = listOf(WasiPreopen("/", fileSystem.root))),
        )
        wasi.attach(memory)
        val readOnly = openFile(
            wasi,
            memory,
            "file.txt",
            WasiRights.FD_READ or WasiRights.FD_FILESTAT_GET,
        )

        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_tell", i32(readOnly), i32(0)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_allocate", i32(readOnly), i64(0), i64(1)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_datasync", i32(readOnly)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_sync", i32(readOnly)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_fdstat_set_flags", i32(readOnly), i32(WasiFdFlags.APPEND)),
        )
        assertEquals(
            WasiErrno.INVAL.code,
            call(wasi, "fd_fdstat_set_flags", i32(readOnly), i32(32)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_pread", i32(readOnly), i32(64), i32(0), i64(0), i32(32)),
        )

        val positioned = openFile(
            wasi,
            memory,
            "file.txt",
            WasiRights.FD_READ or WasiRights.FD_SEEK,
        )
        assertEquals(
            WasiErrno.OVERFLOW.code,
            call(wasi, "fd_pread", i32(positioned), i32(64), i32(0), i64(-1), i32(32)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_filestat_get", i32(positioned), i32(128)),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(wasi, "fd_allocate", i32(3), i64(0), i64(1)),
        )
        assertEquals(
            WasiErrno.ISDIR.code,
            call(wasi, "fd_sync", i32(3)),
        )
        assertEquals(
            WasiErrno.BADF.code,
            call(wasi, "fd_sync", i32(999)),
        )
    }

    @Test
    fun streamTransfersReportProgressBeforeAFailureAndPreserveFirstErrors() {
        var reads = 0
        val writes = mutableListOf<String>()
        val wasi = WasiPreview1(
            WasiConfig(
                standardInput = WasiInput { requested ->
                    assertEquals(2, requested)
                    if (++reads > 1) throw WasiFileSystemException(WasiErrno.IO)
                    "ab".encodeToByteArray()
                },
                standardOutput = WasiOutput { bytes ->
                    writes.add(bytes.decodeToString())
                    if (writes.size > 1) throw WasiFileSystemException(WasiErrno.IO)
                    bytes.size
                },
            ),
        )
        val memory = vectorMemory()
        wasi.attach(memory)

        assertEquals(0, call(wasi, "fd_read", i32(0), i32(0), i32(3), i32(32)))
        assertEquals(2u, memory.u32(32))
        assertEquals("abcd", memory.load(64, 4).decodeToString())
        assertEquals(2, reads)
        assertEquals(0, call(wasi, "fd_write", i32(1), i32(0), i32(3), i32(36)))
        assertEquals(2u, memory.u32(36))
        assertEquals(listOf("ab", "cd"), writes)

        memory.store(32, ByteArray(8) { 0x55 })
        assertEquals(WasiErrno.IO.code, call(wasi, "fd_read", i32(0), i32(16), i32(1), i32(32)))
        assertEquals(WasiErrno.IO.code, call(wasi, "fd_write", i32(1), i32(16), i32(1), i32(36)))
        assertEquals(0x55555555u, memory.u32(32))
        assertEquals(0x55555555u, memory.u32(36))
    }

    @Test
    fun fileTransfersReturnPartialCountsAndAdvanceOnlyTheSequentialCursor() {
        val fs = InMemoryFileSystem()
        fs.writeFile("file", "0123456789".encodeToByteArray())
        val positions = mutableListOf<Long>()
        val directory = object : WasiDirectory by fs.root {
            override suspend fun open(path: String, options: WasiPathOpenOptions): WasiOpenedResource {
                val handle = (fs.root.open(path, options) as WasiOpenedFile).file
                return WasiOpenedFile(
                    object : WasiFileHandle by handle {
                        private fun record(position: Long) {
                            positions.add(position)
                            if (positions.size % 2 == 0) throw WasiFileSystemException(WasiErrno.IO)
                        }

                        override suspend fun read(position: Long, maximumBytes: Int): ByteArray {
                            record(position)
                            return handle.read(position, maximumBytes)
                        }

                        override suspend fun write(position: Long, bytes: ByteArray): Int {
                            record(position)
                            return handle.write(position, bytes)
                        }
                    },
                )
            }
        }
        val memory = vectorMemory()
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/", directory))))
        wasi.attach(memory)
        val fd = openFile(
            wasi, memory, "file",
            WasiRights.FD_READ or WasiRights.FD_WRITE or WasiRights.FD_SEEK or WasiRights.FD_TELL,
        )

        fun checkPosition(expected: ULong) {
            assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(40)))
            assertEquals(expected, memory.u64(40))
        }
        assertEquals(0, call(wasi, "fd_pread", i32(fd), i32(0), i32(3), i64(3), i32(32)))
        assertEquals(2u, memory.u32(32))
        assertEquals("34cd", memory.load(64, 4).decodeToString())
        checkPosition(0u)
        assertEquals(0, call(wasi, "fd_pwrite", i32(fd), i32(0), i32(3), i64(6), i32(36)))
        assertEquals(2u, memory.u32(36))
        checkPosition(0u)
        assertEquals(0, call(wasi, "fd_read", i32(fd), i32(0), i32(3), i32(48)))
        assertEquals(2u, memory.u32(48))
        checkPosition(2u)
        assertEquals(0, call(wasi, "fd_write", i32(fd), i32(0), i32(3), i32(52)))
        assertEquals(2u, memory.u32(52))
        checkPosition(4u)
        assertEquals(listOf(3L, 5L, 6L, 8L, 0L, 2L, 2L, 4L), positions)
        assertEquals("0101453489", fs.readFile("file").decodeToString())
    }

    @Test
    fun vectorAndResultRangesAreCheckedBeforeTransferringAnything() {
        var calls = 0
        val wasi = WasiPreview1(
            WasiConfig(standardInput = WasiInput {
                calls++
                ByteArray(0)
            }),
        )
        val memory = vectorMemory()
        wasi.attach(memory)
        memory.iovec(address = 16, buffer = 65535, length = 2)
        assertEquals(WasiErrno.FAULT.code, call(wasi, "fd_read", i32(0), i32(0), i32(3), i32(32)))
        assertEquals(WasiErrno.FAULT.code, call(wasi, "fd_read", i32(0), i32(0), i32(1), i32(65535)))
        assertEquals(0, calls)

        // Every range fits, but the result cannot represent 1024 * 4 MiB.
        val large = MemoryInstance(MemoryType(Limits(min = 64u, max = 64u)))
        val other = WasiPreview1(wasi.config)
        other.attach(large)
        repeat(1024) { large.iovec(address = it * 8, buffer = 0, length = 4 * 1024 * 1024) }
        assertEquals(WasiErrno.OVERFLOW.code, call(other, "fd_read", i32(0), i32(0), i32(1024), i32(8192)))
        assertEquals(0, calls)
    }

    @Test
    fun shortTransfersStopAndCancellationIsNeverConvertedToSuccess() {
        var reads = 0
        var writes = 0
        val cancellation = CancellationException("stream stopped")
        val wasi = WasiPreview1(
            WasiConfig(
                standardInput = WasiInput {
                    reads++
                    byteArrayOf(42)
                },
                standardOutput = WasiOutput { bytes ->
                    if (++writes == 2) throw cancellation
                    bytes.size
                },
            ),
        )
        val memory = vectorMemory()
        wasi.attach(memory)
        assertEquals(0, call(wasi, "fd_read", i32(0), i32(0), i32(3), i32(32)))
        assertEquals(1, reads)
        assertEquals(1u, memory.u32(32))
        assertEquals("*ycd", memory.load(64, 4).decodeToString())
        assertSame(cancellation, assertFailsWith<CancellationException> {
            call(wasi, "fd_write", i32(1), i32(0), i32(3), i32(36))
        })
        assertEquals(0u, memory.u32(36))
    }

    @Test
    fun fileTransfersStopAtTheLargestRepresentableCursorBeforeCallingTheHost() {
        val writes = mutableListOf<Pair<Long, String>>()
        val handle = object : WasiFileHandle {
            override suspend fun size(): Long = Long.MAX_VALUE
            override suspend fun read(position: Long, maximumBytes: Int): ByteArray {
                assertEquals(Long.MAX_VALUE - 1, position)
                assertEquals(1, maximumBytes)
                return byteArrayOf(42)
            }

            override suspend fun write(position: Long, bytes: ByteArray): Int {
                writes.add(position to bytes.decodeToString())
                return bytes.size
            }

            override suspend fun close() = Unit
        }
        val directory = object : WasiDirectory by InMemoryFileSystem().root {
            override suspend fun open(path: String, options: WasiPathOpenOptions) = WasiOpenedFile(handle)
        }
        val memory = vectorMemory()
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/", directory))))
        wasi.attach(memory)
        val fd = openFile(
            wasi, memory, "file",
            WasiRights.FD_READ or WasiRights.FD_WRITE or WasiRights.FD_SEEK or WasiRights.FD_TELL,
        )
        val last = Long.MAX_VALUE - 1
        assertEquals(0, call(wasi, "fd_seek", i32(fd), i64(last), i32(0), i32(48)))
        assertEquals(0, call(wasi, "fd_write", i32(fd), i32(0), i32(3), i32(32)))
        assertEquals(1u, memory.u32(32))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(48)))
        assertEquals(Long.MAX_VALUE.toULong(), memory.u64(48))
        assertEquals(WasiErrno.FBIG.code, call(wasi, "fd_write", i32(fd), i32(0), i32(3), i32(32)))
        assertEquals(0, call(wasi, "fd_pwrite", i32(fd), i32(0), i32(3), i64(last), i32(36)))
        assertEquals(1u, memory.u32(36))
        assertEquals(listOf(last to "x", last to "x"), writes)

        assertEquals(0, call(wasi, "fd_pread", i32(fd), i32(0), i32(3), i64(last), i32(40)))
        assertEquals(1u, memory.u32(40))
        assertEquals("*ycd", memory.load(64, 4).decodeToString())
        assertEquals(0, call(wasi, "fd_read", i32(fd), i32(0), i32(3), i32(44)))
        assertEquals(0u, memory.u32(44))
    }

    @Test
    fun seekImpliesTellAndTellAllowsOnlyQueriesOfTheCurrentPosition() {
        val fs = InMemoryFileSystem()
        fs.writeFile("file", "abc".encodeToByteArray())
        val preopen = WasiPreopen("/", fs.root, rightsInheriting = WasiRights.FD_SEEK)
        val memory = memory()
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(preopen)))
        wasi.attach(memory)
        val fd = openFile(wasi, memory, "file", WasiRights.FD_SEEK)
        fun seek(offset: Long, whence: Int): Int =
            call(wasi, "fd_seek", i32(fd), i64(offset), i32(whence), i32(64))
        fun setRights(rights: ULong): Int =
            call(wasi, "fd_fdstat_set_rights", i32(fd), i64(rights.toLong()), i64(0))

        assertEquals(0, seek(2, 0))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(72)))
        assertEquals(2uL, memory.u64(72))
        assertEquals(0, setRights(WasiRights.FD_TELL))
        assertEquals(0, seek(0, 1))
        assertEquals(2uL, memory.u64(64))
        assertEquals(WasiErrno.NOTCAPABLE.code, seek(0, 0))
        assertEquals(WasiErrno.NOTCAPABLE.code, seek(1, 1))
        assertEquals(WasiErrno.NOTCAPABLE.code, seek(0, 2))
        assertEquals(WasiErrno.NOTCAPABLE.code, setRights(WasiRights.FD_SEEK))
        assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(80)))
        assertEquals(2uL, memory.u64(80))
        assertEquals(0, setRights(0u))
        assertEquals(WasiErrno.NOTCAPABLE.code, seek(0, 1))
        assertEquals(WasiErrno.NOTCAPABLE.code, call(wasi, "fd_tell", i32(fd), i32(72)))
    }

    @Test
    fun inheritedSeekRightsAllowOpeningAndRetainingTellOnlyFiles() {
        val fs = InMemoryFileSystem()
        fs.writeFile("file", "abc".encodeToByteArray())
        val preopen = WasiPreopen("/", fs.root, rightsInheriting = WasiRights.FD_SEEK)
        val memory = memory()
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(preopen)))
        wasi.attach(memory)
        val fd = openFile(wasi, memory, "file", WasiRights.FD_TELL)
        assertEquals(0, call(wasi, "fd_seek", i32(fd), i64(0), i32(1), i32(64)))
        assertEquals(0uL, memory.u64(64))
        assertEquals(
            0,
            call(
                wasi, "fd_fdstat_set_rights", i32(3), i64(WasiRights.PATH_OPEN.toLong()),
                i64(WasiRights.FD_TELL.toLong()),
            ),
        )
        assertEquals(
            WasiErrno.NOTCAPABLE.code,
            call(
                wasi, "fd_fdstat_set_rights", i32(3), i64(WasiRights.PATH_OPEN.toLong()),
                i64(WasiRights.FD_SEEK.toLong()),
            ),
        )
    }

    @Test
    fun openingFilesReusesFreeSlotsAcrossCloseAndRenumberWithoutOverwritingLiveHandles() {
        val fs = InMemoryFileSystem()
        fs.writeFile("file", "abc".encodeToByteArray())
        val memory = memory()
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/", fs.root))))
        wasi.attach(memory)
        fun open() = openFile(wasi, memory, "file", WasiRights.FD_TELL)
        fun close(fd: Int) = assertEquals(0, call(wasi, "fd_close", i32(fd)))

        repeat(150) { assertEquals(4 + it, open()) }
        close(0)
        close(55)
        close(7)
        close(147)
        close(44)
        assertEquals(0, call(wasi, "fd_renumber", i32(126), i32(10)))
        assertEquals(0, call(wasi, "fd_renumber", i32(16), i32(16)))
        assertEquals(WasiErrno.BADF.code, call(wasi, "fd_close", i32(7)))
        assertEquals(WasiErrno.BADF.code, call(wasi, "fd_renumber", i32(10), i32(55)))
        for (expected in listOf(7, 44, 55, 126, 147, 154)) assertEquals(expected, open())
        repeat(32) {
            close(5)
            assertEquals(5, open())
            assertEquals(155 + it, open())
        }
        for (fd in 4..186) {
            assertEquals(0, call(wasi, "fd_tell", i32(fd), i32(1024)))
            close(fd)
        }
        assertEquals(4, open())
    }

    private fun vectorMemory(): MemoryInstance = memory().apply {
        iovec(address = 0, buffer = 64, length = 2)
        iovec(address = 8, buffer = 0, length = 0)
        iovec(address = 16, buffer = 66, length = 2)
        store(64, "xycd".encodeToByteArray())
    }

    private fun openFile(
        wasi: WasiPreview1,
        memory: MemoryInstance,
        path: String,
        rights: ULong,
    ): Int {
        val bytes = path.encodeToByteArray()
        memory.store(1024, bytes)
        assertEquals(
            0,
            call(
                wasi,
                "path_open",
                i32(3),
                i32(0),
                i32(1024),
                i32(bytes.size),
                i32(0),
                i64(rights.toLong()),
                i64(0),
                i32(0),
                i32(1100),
            ),
        )
        return memory.u32(1100).toInt()
    }

    private fun call(
        wasi: WasiPreview1,
        name: String,
        vararg arguments: Value,
    ): Int = runImmediateDescriptorTest {
        val results = wasi.hostImport(name).fn.call(arguments.toList())
        if (results.isEmpty()) 0 else (results.single() as Value.I32).v
    }

    private fun memory(): MemoryInstance =
        MemoryInstance(MemoryType(Limits(min = 1u, max = 1u)))

    private fun i32(value: Int): Value = Value.I32(value)
    private fun i64(value: Long): Value = Value.I64(value)

    private fun MemoryInstance.u32(address: Int): UInt {
        val bytes = load(address.toLong(), 4)
        return bytes[0].toUByte().toUInt() or
            (bytes[1].toUByte().toUInt() shl 8) or
            (bytes[2].toUByte().toUInt() shl 16) or
            (bytes[3].toUByte().toUInt() shl 24)
    }

    private fun MemoryInstance.u64(address: Int): ULong {
        val bytes = load(address.toLong(), 8)
        var value = 0uL
        bytes.forEachIndexed { index, byte ->
            value = value or (byte.toUByte().toULong() shl (index * 8))
        }
        return value
    }

    private fun MemoryInstance.iovec(
        address: Int,
        buffer: Int,
        length: Int,
    ) {
        store(
            address.toLong(),
            byteArrayOf(
                buffer.toByte(),
                (buffer ushr 8).toByte(),
                (buffer ushr 16).toByte(),
                (buffer ushr 24).toByte(),
                length.toByte(),
                (length ushr 8).toByte(),
                (length ushr 16).toByte(),
                (length ushr 24).toByte(),
            ),
        )
    }
}

private fun <T> runImmediateDescriptorTest(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    block.startCoroutine(
        object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) {
                outcome = result
            }
        },
    )
    return checkNotNull(outcome) { "operation suspended unexpectedly" }.getOrThrow()
}
