@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.wasi.NativeFileSystem
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import platform.posix.mkdtemp
import platform.posix.rmdir
import platform.posix.unlink
import kotlin.test.Test

class NativeFilesystemTest {
    @Test
    fun diskMatchesInMemory() = runBlocking {
        val path = memScoped {
            val root = getenv("TMPDIR")?.toKString()?.takeIf { it.isNotEmpty() } ?: "/tmp"
            checkNotNull(mkdtemp("$root/kwasm-components.XXXXXX".cstr.getPointer(this))).toKString()
        }
        val directory = NativeFileSystem(path)
        try {
            checkFilesystem(directory)
            checkPreview2Files(directory)
        } finally {
            directory.close()
            for (file in listOf("link", "other", "alias", "sub/a")) unlink("$path/$file")
            rmdir("$path/sub")
            unlink("$path/data")
            unlink("$path/renamed")
            rmdir(path)
        }
    }
}
