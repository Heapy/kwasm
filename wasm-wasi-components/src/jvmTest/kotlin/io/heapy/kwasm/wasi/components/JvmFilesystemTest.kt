package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.wasi.JvmFileSystem
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

class JvmFilesystemTest {
    @Test
    fun diskMatchesInMemory() = runBlocking {
        val root = Files.createTempDirectory("kwasm-component")
        try {
            val directory = JvmFileSystem(root)
            checkFilesystem(directory)
            checkPreview2Files(directory)
        } finally {
            root.toFile().deleteRecursively()
        }
        Unit
    }
}
