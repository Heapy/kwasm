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
            checkFilesystem(JvmFileSystem(root))
        } finally {
            root.toFile().deleteRecursively()
        }
        Unit
    }
}
