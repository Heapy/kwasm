package io.heapy.kwasm.wasi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class DirectoryPathTest {
    @Test
    fun metadataAndOpenRespectDirectoryPathsInMemory() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.writeFile("source.txt", "payload".encodeToByteArray())
        fs.root.createDirectory("dir")
        checkDirectoryPaths(fs.root, "dir")
    }
}

internal suspend fun checkDirectoryPaths(root: WasiDirectory, child: String) {
    val directory = (root.open(child, WasiPathOpenOptions(requireDirectory = true)) as WasiOpenedDirectory).directory
    for (current in listOf(root, directory)) {
        val self = current.statSelf()
        for (path in listOf(".", "./", ".//./.")) {
            val stat = current.stat(path, followSymlinks = false)
            assertEquals(WasiFileType.DIRECTORY, stat.fileType)
            assertEquals(self.inode, stat.attributes.inode)
        }
        val stamp = 1_700_000_000_000_000_000uL
        current.setTimes("./.", false, null, stamp)
        assertEquals(stamp, current.statSelf().modificationTimeNanos)
        assertEquals(WasiErrno.NOENT, assertFailsWith<WasiFileSystemException> {
            current.stat("", followSymlinks = false)
        }.errno)
        assertEquals(WasiErrno.NOTCAPABLE, assertFailsWith<WasiFileSystemException> {
            current.stat("/", followSymlinks = false)
        }.errno)
    }
    val expected = directory.statSelf().inode
    for (suffix in listOf("/", "//", "/.", "/./")) {
        assertEquals(expected, root.stat(child + suffix, followSymlinks = true).attributes.inode)
        val file = "source.txt" + suffix
        val before = root.stat("source.txt", followSymlinks = false).attributes
        assertEquals(WasiErrno.NOTDIR, assertFailsWith<WasiFileSystemException> {
            root.stat(file, followSymlinks = true)
        }.errno)
        assertEquals(WasiErrno.NOTDIR, assertFailsWith<WasiFileSystemException> {
            root.setTimes(file, false, null, 1_600_000_000_000_000_000uL)
        }.errno)
        assertEquals(WasiErrno.NOTDIR, assertFailsWith<WasiFileSystemException> {
            root.open(file, WasiPathOpenOptions(write = true, truncate = true))
        }.errno)
        val after = root.stat("source.txt", followSymlinks = false).attributes
        assertEquals(before.modificationTimeNanos, after.modificationTimeNanos)
        assertEquals(before.size, after.size)
    }
    checkEntryNames(root, child)
}

private suspend fun checkEntryNames(root: WasiDirectory, child: String) {
    val source = root.stat("source.txt", false)
    val directory = root.stat(child, false)
    suspend fun rejected(expected: WasiErrno, operation: suspend () -> Unit) {
        assertEquals(expected, assertFailsWith<WasiFileSystemException> { operation() }.errno)
        assertEquals(source.attributes.inode, root.stat("source.txt", false).attributes.inode)
        assertEquals(directory.attributes.inode, root.stat(child, false).attributes.inode)
    }

    for (name in listOf("$child/.", "$child/./", "$child/nested/..")) {
        rejected(WasiErrno.INVAL) { root.removeDirectory(name) }
        rejected(WasiErrno.INVAL) { root.rename(name, root, "other") }
        rejected(WasiErrno.INVAL) { root.rename("source.txt", root, name) }
    }
    rejected(WasiErrno.INVAL) { root.unlinkFile("source.txt/.") }
    rejected(WasiErrno.INVAL) { root.createDirectory("new/.") }
    rejected(WasiErrno.INVAL) { root.createSymbolicLink("source.txt", "other/.") }
    rejected(WasiErrno.INVAL) { root.link("source.txt", false, root, "other/.") }
    rejected(WasiErrno.NOTCAPABLE) { root.rename("../.", root, "other") }
    rejected(WasiErrno.NOTDIR) { root.rename("source.txt//", root, "other") }
    rejected(WasiErrno.NOTDIR) { root.rename("source.txt", root, "other/") }
    rejected(WasiErrno.NOTDIR) { root.rename("source.txt", root, "source.txt/") }
    rejected(WasiErrno.NOTDIR) { root.link("source.txt/", false, root, "other") }
    root.createSymbolicLink("source.txt", "test-link")
    try {
        rejected(WasiErrno.NOTDIR) { root.readLink("test-link/") }
        rejected(WasiErrno.NOTDIR) { root.rename("test-link/", root, "other") }
        assertEquals("source.txt", root.readLink("test-link").decodeToString())
    } finally {
        root.unlinkFile("test-link")
    }
    assertEquals(WasiErrno.NOENT, assertFailsWith<WasiFileSystemException> {
        root.stat("other", false)
    }.errno)
    root.rename("$child/", root, "other/")
    assertEquals(directory.attributes.inode, root.stat("other", false).attributes.inode)
    root.rename("other", root, child)
}
