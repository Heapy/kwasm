package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

private class Files(config: WasiConfig) {
    val host = Host(WasiComponents(config))
    val b = WasiBindings().also { host.preview2Files(it) }
    val none = emptySet<String>()
    private val types = "filesystem/types"

    suspend fun call(method: String, vararg args: Any?): Any? =
        b.member(types, "[method]descriptor.$method").call(args.toList())

    suspend fun value(method: String, vararg args: Any?): Any? {
        val result = call(method, *args) as ComponentVariant
        assertEquals("ok", result.case, "$method returned $result")
        return result.value
    }

    suspend fun next(entry: ComponentResource): String? {
        val result = b.member(types, "[method]directory-entry-stream.read-directory-entry")
            .call(listOf(entry)) as ComponentVariant
        assertEquals("ok", result.case)
        val option = result.value as ComponentVariant
        if (option.case == "none") return null
        return (option.value as ComponentRecord)["name"] as String
    }
}

internal suspend fun checkPreview2Files(dir: WasiDirectory) {
    val files = Files(WasiConfig(preopens = listOf(WasiPreopen(".", dir))))
    with(files) {
        val d = host.directories().single().first() as Descriptor
        val read = setOf("read")
        val rw = setOf("read", "write")
        assertEquals("directory", value("get-type", d))
        assertEquals(err("not-permitted"), call("stat-at", d, none, "../outside"))
        assertEquals(err("no-entry"), call("stat-at", d, none, "missing"))
        assertEquals(err("not-permitted"), call("symlink-at", d, "/outside", "bad"))
        assertEquals(err("not-permitted"), call("open-at", d, none, "/outside", none, read))
        value("create-directory-at", d, "sub")
        val dirOnly = setOf("directory")
        val locked = value("open-at", d, none, "sub", dirOnly, read) as Descriptor
        assertEquals(err("read-only"), call("create-directory-at", locked, "blocked"))
        assertEquals(err("read-only"), call("open-at", locked, none, ".", dirOnly, setOf("mutate-directory")))
        locked.drop()
        val writable = value("open-at", d, none, "sub", dirOnly, setOf("mutate-directory")) as Descriptor
        value("create-directory-at", writable, "ok")
        value("remove-directory-at", writable, "ok")
        writable.drop()
        val file = value("open-at", d, none, "sub/a", setOf("create", "exclusive"), rw) as Descriptor
        assertEquals(rw, value("get-flags", file))
        assertEquals("regular-file", value("get-type", file))
        assertEquals(err("exist"), call("open-at", d, none, "sub/a", setOf("create", "exclusive"), rw))
        assertEquals(err("not-directory"), call("read-directory", file))
        assertEquals(err("is-directory"), call("read", d, 4L, 0L))
        val before = value("metadata-hash", file)
        assertEquals(3L, value("write", file, "abc".encodeToByteArray(), 1L))
        val partial = value("read", file, 2L, 0L) as List<*>
        assertContentEquals(byteArrayOf(0, 97), partial.first() as ByteArray)
        assertEquals(false, partial.last())
        val rest = value("read", file, 20L, 2L) as List<*>
        assertContentEquals(byteArrayOf(98, 99), rest.first() as ByteArray)
        assertEquals(true, rest.last())
        val empty = value("read", file, 2L, 8L) as List<*>
        assertTrue((empty.first() as ByteArray).isEmpty())
        assertEquals(true, empty.last())
        assertEquals(err("overflow"), call("read", file, 1L, -1L))
        assertEquals(err("overflow"), call("write", file, byteArrayOf(0), Long.MAX_VALUE))
        assertEquals(err("file-too-large"), call("set-size", file, -1L))
        value("set-size", file, 2L)
        value("advise", file, 0L, 2L, "random")
        value("sync-data", file)
        value("sync", file)
        val unchanged = ComponentVariant("no-change")
        val stamp = ComponentVariant("timestamp", ComponentRecord("seconds" to 1_700_000_123L, "nanoseconds" to 0))
        value("set-times", file, unchanged, stamp)
        val stat = value("stat", file) as ComponentRecord
        assertEquals(2L, stat["size"])
        assertEquals("regular-file", stat["type"])
        assertEquals(option(stamp.value), stat["data-modification-timestamp"])
        assertNotEquals(before, value("metadata-hash", file))
        value("set-times-at", d, none, "sub/a", stamp, unchanged)
        assertEquals(value("metadata-hash", file), value("metadata-hash-at", d, none, "sub/a"))
        val attr = value("stat-at", d, none, "sub/a") as ComponentRecord
        assertEquals(option(stamp.value), attr["data-access-timestamp"])
        value("link-at", d, none, "sub/a", d, "alias")
        val alias = value("open-at", d, none, "alias", none, read) as Descriptor
        assertEquals(true, call("is-same-object", alias, file))
        assertEquals(false, call("is-same-object", alias, d))
        assertEquals(err("not-permitted"), call("write", alias, byteArrayOf(1), 0L))
        assertEquals(ok(), call("sync", alias))
        val replace = value("write-via-stream", file, 1L) as Output
        val append = value("append-via-stream", file) as Output
        file.drop()
        assertEquals(ok(), replace.write("XY".encodeToByteArray(), blocking = true))
        assertEquals(ok(), append.write("Z".encodeToByteArray(), blocking = true))
        replace.drop()
        append.drop()
        val written = value("read", alias, 5L, 0L) as List<*>
        assertContentEquals(byteArrayOf(0, 88, 89, 90), written.first() as ByteArray)
        alias.drop()
        value("symlink-at", d, "sub/a", "link")
        assertEquals("sub/a", value("readlink-at", d, "link"))
        value("rename-at", d, "alias", d, "other")
        val entries = value("read-directory", d) as ComponentResource
        val second = value("read-directory", d) as ComponentResource
        suspend fun list(cursor: ComponentResource): Set<String> {
            val names = mutableSetOf<String>()
            while (true) assertTrue(names.add(next(cursor) ?: break))
            assertNull(next(cursor))
            cursor.drop()
            return names
        }
        assertEquals(setOf("sub", "link", "other"), list(entries))
        assertEquals(setOf("sub", "link", "other"), list(second))
        for (name in listOf("link", "other", "sub/a")) value("unlink-file-at", d, name)
        value("remove-directory-at", d, "sub")
        d.drop()
        assertEquals(0, host.descriptors)
    }
}

class Preview2FilesystemTest {
    @Test
    fun fullDescriptorApi(): Unit = runBlocking {
        checkPreview2Files(InMemoryFileSystem().root)
    }

    @Test
    fun identicalInodesAcrossIsolatedRootsNeverCompareEqual(): Unit = runBlocking {
        val a = InMemoryFileSystem()
        val b = InMemoryFileSystem()
        val files = Files(WasiConfig(preopens = listOf(WasiPreopen("a", a.root), WasiPreopen("b", b.root))))
        with(files) {
            val (x, y) = host.directories().map { it.first() as Descriptor }
            assertEquals(false, call("is-same-object", x, y))
            val da = value("open-at", x, none, "x", setOf("create"), setOf("write")) as Descriptor
            val db = value("open-at", y, none, "x", setOf("create"), setOf("write")) as Descriptor
            assertEquals(da.stat().inode, db.stat().inode)
            assertEquals(false, call("is-same-object", da, db))
            listOf(x, y, da, db).forEach { it.drop() }
        }
    }

    @Test
    fun inheritedRightsAndTransferBudgetAreEnforcedBeforeAccess(): Unit = runBlocking {
        val fs = InMemoryFileSystem()
        fs.writeFile("item", "test".encodeToByteArray())
        val files = Files(WasiConfig(
            preopens = listOf(WasiPreopen(".", fs.root, rightsBase = WasiRights.PATH_OPEN,
                rightsInheriting = WasiRights.FD_READ)),
            limits = WasiLimits(maxTransferBytes = 2),
        ))
        with(files) {
            val d = host.directories().single().first() as Descriptor
            assertEquals(err("read-only"), call("open-at", d, none, "item", setOf("truncate"), setOf("write")))
            assertEquals(err("read-only"), call("create-directory-at", d, "nested"))
            assertEquals(err("not-permitted"), call("read-directory", d))
            val file = value("open-at", d, none, "item", none, setOf("read")) as Descriptor
            assertEquals(err("not-permitted"), call("stat", file))
            assertEquals(err("not-permitted"), call("write", file, byteArrayOf(1), 0L))
            val read = value("read", file, -1L, 0L) as List<*>
            assertEquals("te", (read.first() as ByteArray).decodeToString())
            assertEquals(false, read.last())
            file.drop()
            d.drop()
        }
    }
}
