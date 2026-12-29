package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.*
import kotlin.test.*

private class Source(vararg chunks: String) : ComponentStream {
    private val values = ArrayDeque(chunks.toList())
    var closed = false
    override suspend fun read(maxElements: Int) = values.removeFirstOrNull()?.encodeToByteArray()?.elements()
    override suspend fun drop() { closed = true }
}

private fun filesystem(directory: WasiDirectory) = Host(WasiComponents(WasiConfig(
    preopens = listOf(WasiPreopen(".", directory)),
)))

internal suspend fun checkFilesystem(directory: WasiDirectory) {
    val host = filesystem(directory)
    val d = host.directories().single().first() as Descriptor
    val b = WasiBindings().also { host.preview3Files(it) }
    suspend fun perform(method: String, vararg args: Any?): ComponentVariant =
        b.member("filesystem/types", "[method]descriptor.$method", "0.3.3").call(args.toList()) as ComponentVariant
    val flags = emptySet<String>()
    assertEquals(err(ComponentVariant("not-permitted")), perform("stat-at", d, flags, "../outside"))
    val file = (perform("open-at", d, flags, "data", setOf("create", "exclusive"), setOf("read", "write")).value as Descriptor)
    val source = Source("abc", "def")
    assertEquals(ok(), host.fileOutput(file, source, 0).await())
    assertTrue(source.closed)
    assertEquals(ok(), host.fileOutput(file, Source("x"), 1).await())
    assertEquals(ok(), host.fileOutput(file, Source("!"), null).await())
    assertEquals(7uL, file.stat().size)
    val input = host.fileInput(file, 1)
    file.drop()
    val content = mutableListOf<Any?>()
    (input[0] as ComponentStream).consume(2) { content.addAll(it) }
    assertEquals("xcdef!", content.bytes().decodeToString())
    assertEquals(ok(), (input[1] as ComponentFuture).await())
    assertEquals(ok(), perform("symlink-at", d, "data", "ref"))
    assertEquals(ok("data"), perform("readlink-at", d, "ref"))
    assertEquals(ok(), perform("unlink-file-at", d, "ref"))
    assertEquals(err(ComponentVariant("no-entry")), perform("readlink-at", d, "ref"))
    assertEquals(ok(), perform("rename-at", d, "data", d, "renamed"))
    assertEquals(ok(), perform("unlink-file-at", d, "renamed"))
    d.drop()
    assertEquals(0, host.descriptors)
}

class FilesystemTest {
    @Test
    fun positionedIoSurvivesDroppingTheDescriptor() = runBlocking {
        checkFilesystem(InMemoryFileSystem().root)
    }

    @Test
    fun capabilityEscapesAndDirectoryMutationsAreDeniedBeforeAccess() = runBlocking {
        val fs = InMemoryFileSystem()
        val host = Host(WasiComponents(WasiConfig(
            preopens = listOf(WasiPreopen(".", fs.root, rightsBase = WasiRights.PATH_OPEN or WasiRights.FD_READDIR)),
        )))
        val d = host.directories().single().first() as Descriptor
        val b = WasiBindings().also { host.preview3Files(it) }
        suspend fun open(path: String, flags: Set<String>) = b.member(
            "filesystem/types", "[method]descriptor.open-at", "0.3.3",
        ).call(listOf(d, emptySet<String>(), path, flags, emptySet<String>()))
        assertEquals(err(ComponentVariant("read-only")), open("new", setOf("create")))
        assertFalse(fs.exists("new"))
        assertEquals(err(ComponentVariant("not-permitted")), open("../escape", emptySet()))
        assertEquals(err(ComponentVariant("not-permitted")), open("/absolute", emptySet()))
        d.drop()
    }

    @Test
    fun directoryMutationsUseTheirOwnGrantsWithoutRequiringFileCreation() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.writeFile("old", byteArrayOf(1))
        val host = Host(WasiComponents(WasiConfig(
            preopens = listOf(WasiPreopen(".", fs.root, rightsBase = WasiRights.PATH_UNLINK_FILE,
                rightsInheriting = 0uL)),
        )))
        val parent = host.directories().single().first() as Descriptor
        val b = WasiBindings().also { host.preview3Files(it) }
        suspend fun call(method: String, path: String) =
            b.member("filesystem/types", "[method]descriptor.$method", "0.3.3").call(listOf(parent, path))
        try {
            assertEquals(ok(), call("unlink-file-at", "old"))
            assertFalse(fs.exists("old"))
            assertEquals(err(ComponentVariant("not-permitted")), call("create-directory-at", "other"))
            assertFalse(fs.exists("other"))
        } finally { parent.drop() }
    }

    @Test
    fun syncIsANoOpForReadOnlyFilesEvenWithoutWriteOrSyncRights() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.writeFile("data", byteArrayOf(1))
        val host = Host(WasiComponents(WasiConfig(
            preopens = listOf(WasiPreopen(".", fs.root, rightsInheriting = WasiRights.FD_READ)),
        )))
        val parent = host.directories().single().first() as Descriptor
        val file = host.open(parent, emptySet(), "data", emptySet(), setOf("read"))
        val bindings = WasiBindings().also { host.preview3Files(it) }
        try {
            for (method in listOf("sync", "sync-data")) {
                val sync = bindings.member("filesystem/types", "[method]descriptor.$method", "0.3.3")
                assertEquals(ok(), sync.call(listOf(file)))
            }
        } finally {
            file.drop()
            parent.drop()
        }
    }

    @Test
    fun partialWriteAndCancellationReleaseTheRetainedFile() = runBlocking {
        withTimeout(5_000) {
            var closed = 0
            val wrote = CompletableDeferred<Long>()
            val cancelled = CompletableDeferred<Unit>()
            val handle = object : WasiFileHandle {
                override suspend fun size() = 0L
                override suspend fun read(position: Long, maximumBytes: Int) = byteArrayOf()
                override suspend fun write(position: Long, bytes: ByteArray): Int {
                    if (position == 4L) return 2
                    wrote.complete(position)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
                override suspend fun close() { closed++ }
            }
            val file = Descriptor(null, handle, WasiRights.FD_WRITE, 0uL, setOf("write")) {}
            val source = Source("abcd")
            val host = Host(WasiComponents())
            val future = host.fileOutput(file, source, 4)
            assertEquals(6L, wrote.await())
            file.drop()
            assertEquals(0, closed)
            future.drop()
            cancelled.await()
            assertTrue(source.closed)
            assertEquals(1, closed)
        }
    }
}
