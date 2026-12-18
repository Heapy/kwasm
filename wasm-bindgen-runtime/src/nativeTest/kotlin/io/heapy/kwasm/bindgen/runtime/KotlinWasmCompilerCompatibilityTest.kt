@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.bindgen.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.posix.getenv

class KotlinWasmCompilerCompatibilityTest {
    @Test
    fun linkedCompilerOutputsDecodeValidateInstantiateAndExecute(): Unit = runBlocking {
        val binaries = required("KWASM_COMPILER_BINARIES").split(':')
        val versions = required("KWASM_COMPILER_VERSIONS").split(',')
        val codeSamples = required("KWASM_GUEST_CODE_SAMPLES").toInt()
        val profile = getenv("KWASM_PROFILE_GUEST_HEAP")?.toKString().toBoolean()
        assertEquals(required("KWASM_COMPILER_REQUIRED").split(','), versions)
        assertEquals(versions.size, versions.distinct().size)
        assertEquals(versions.size, binaries.size)
        assertEquals(binaries.size, binaries.distinct().size)
        for ((version, path) in versions.zip(binaries)) {
            val bytes = SystemFileSystem.source(Path(path)).buffered().use { it.readByteArray() }
            CompilerGuest.execute(version, path.substringAfterLast('/'), bytes, profile, codeSamples)
            println("KWASM_KOTLIN_WASM_COMPATIBILITY_PASS compiler=$version")
        }
    }

    private fun required(name: String): String =
        checkNotNull(getenv(name)?.toKString()?.takeIf(String::isNotBlank)) { "$name was not configured" }
}
