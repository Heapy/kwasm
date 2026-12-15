package io.heapy.kwasm.wasi

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class WasiBufferTest {
    @Test
    fun fileLimitCoversReplacementsLinkedHandlesAndNewGuestFiles(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { InMemoryFileSystem.withFileSizeLimit(-1) }
        val fs = InMemoryFileSystem.withFileSizeLimit(maxFileBytes = 5)
        fs.writeFile("original", byteArrayOf(1, 2, 3))
        fs.root.link("original", false, fs.root, "alias")
        val options = WasiPathOpenOptions(read = true, write = true)
        val file = (fs.root.open("alias", options) as WasiOpenedFile).file
        val before = file.stat()
        assertFailsWith<IllegalArgumentException> { fs.writeFile("original", ByteArray(6)) }
        assertFailsWith<IllegalArgumentException> { fs.writeFile("missing/file", ByteArray(6)) }
        assertTrue(!fs.exists("missing"))
        assertEquals(WasiErrno.FBIG, assertFailsWith<WasiFileSystemException> { file.setSize(6) }.errno)
        assertEquals(WasiErrno.FBIG, assertFailsWith<WasiFileSystemException> { file.allocate(3, 3) }.errno)
        val failure = assertFailsWith<WasiFileSystemException> { file.write(2, ByteArray(4)) }
        assertEquals(WasiErrno.FBIG, failure.errno)
        assertEquals(before, file.stat())
        assertContentEquals(byteArrayOf(1, 2, 3), fs.readFile("original"))

        file.write(4, byteArrayOf(5))
        assertContentEquals(byteArrayOf(1, 2, 3, 0, 5), fs.readFile("original"))
        file.setSize(2)
        file.allocate(2, 3)
        assertContentEquals(byteArrayOf(1, 2, 0, 0, 0), fs.readFile("alias"))
        val other = (fs.root.open("new", options.copy(create = true)) as WasiOpenedFile).file
        other.setSize(5)
        assertEquals(0, other.write(100, byteArrayOf()))
        val over = assertFailsWith<WasiFileSystemException> { other.write(5, byteArrayOf(1)) }
        assertEquals(WasiErrno.FBIG, over.errno)
        assertContentEquals(ByteArray(5), fs.readFile("new"))
    }

    @Test
    fun outputLimitCountsBytesAndCanBeReusedAfterClear(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { BufferWasiOutput.bounded(-1) }
        val output = BufferWasiOutput.bounded(maxBytes = 3)
        assertEquals(2, output.write("π".encodeToByteArray()))
        val over = assertFailsWith<WasiFileSystemException> { output.write(byteArrayOf(1, 2)) }
        assertEquals(WasiErrno.FBIG, over.errno)
        assertEquals("π", output.text())
        assertEquals(1, output.write(byteArrayOf(33)))
        assertEquals("π!", output.text())
        output.clear()
        assertEquals(3, output.write(ByteArray(3)))
        val empty = BufferWasiOutput.bounded(0)
        assertEquals(0, empty.write(byteArrayOf()))
        assertEquals(WasiErrno.FBIG, assertFailsWith<WasiFileSystemException> { empty.write(byteArrayOf(1)) }.errno)
        assertEquals(0, empty.size)
    }

    @Test
    fun streamReadsExcludeUnusedCapacityAndDoNotAliasWrites(): Unit = runBlocking {
        val output = BufferWasiOutput()
        val message = "abπ🌏".encodeToByteArray()
        for (byte in message) {
            val part = byteArrayOf(byte)
            assertEquals(1, output.write(part))
            part[0] = 0
        }
        assertEquals(0, output.write(byteArrayOf()))
        assertEquals(message.size, output.size)
        assertEquals("abπ🌏", output.text())
        val detached = output.bytes()
        output.write(byteArrayOf(0xff.toByte()))
        assertContentEquals(message, detached)
        assertFailsWith<CharacterCodingException> { output.text() }
        output.clear()
        assertEquals(0, output.size)
        assertEquals("", output.text())
        output.write(message)
        output.bytes().fill(0)
        assertContentEquals(message, output.bytes())
    }

    @Test
    fun positionedWritesPreserveHolesAndCannotRevealTruncatedBytes(): Unit = runBlocking {
        val fs = InMemoryFileSystem()
        val initial = ByteArray(128) { (it + 1).toByte() }
        fs.writeFile("ledger", initial)
        initial.fill(0)
        val options = WasiPathOpenOptions(read = true, write = true)
        val file = (fs.root.open("ledger", options) as WasiOpenedFile).file
        val second = (fs.root.open("ledger", options) as WasiOpenedFile).file
        file.setSize(95)
        file.setSize(113)
        assertContentEquals(ByteArray(18), second.read(95, 32))
        val chunk = byteArrayOf(7, 8)
        second.write(116, chunk)
        chunk.fill(1)
        assertContentEquals(byteArrayOf(0, 0, 0, 7, 8), file.read(113, 32))
        assertEquals(118L, file.size())
        assertEquals(118uL, second.stat().size)
        assertEquals(118uL, fs.root.stat("ledger", false).attributes.size)
        val copy = fs.readFile("ledger")
        assertEquals(118, copy.size)
        copy.fill(0)
        assertContentEquals(byteArrayOf(1, 2), file.read(0, 2))
        file.write(0, byteArrayOf(42))
        assertEquals(118L, second.size())
        assertContentEquals(byteArrayOf(42, 2), second.read(0, 2))
        fs.root.open("ledger", options.copy(truncate = true))
        assertEquals(0L, file.size())
        second.setSize(120)
        assertContentEquals(ByteArray(120), fs.readFile("ledger"))
    }

    @Test
    fun emptyWriteBeyondEndDoesNotExtendAFileOrChangeItsTimestamps(): Unit = runBlocking {
        val fs = InMemoryFileSystem()
        fs.writeFile("f", byteArrayOf(1))
        val file = (fs.root.open("f", WasiPathOpenOptions(write = true)) as WasiOpenedFile).file
        val before = file.stat()
        assertEquals(0, file.write(1_024, byteArrayOf()))
        assertEquals(before, file.stat())
        assertContentEquals(byteArrayOf(1), fs.readFile("f"))
        val failure = assertFailsWith<WasiFileSystemException> {
            file.write(Int.MAX_VALUE.toLong(), byteArrayOf(2))
        }
        assertEquals(WasiErrno.FBIG, failure.errno)
        assertEquals(before, file.stat())
    }

    @Test
    fun manySmallAppendsHaveTheSameContentsAsOneWrite(): Unit = runBlocking {
        val output = BufferWasiOutput()
        val fs = InMemoryFileSystem()
        val options = WasiPathOpenOptions(create = true, write = true)
        val file = (fs.root.open("file", options) as WasiOpenedFile).file
        val expected = ByteArray(8_193) { it.toByte() }
        expected.forEachIndexed { index, byte ->
            val part = byteArrayOf(byte)
            file.write(index.toLong(), part)
            output.write(part)
        }
        assertContentEquals(expected, output.bytes())
        assertContentEquals(expected, fs.readFile("file"))
        assertTrue(file.read(expected.size.toLong(), Int.MAX_VALUE).isEmpty())
    }
}
