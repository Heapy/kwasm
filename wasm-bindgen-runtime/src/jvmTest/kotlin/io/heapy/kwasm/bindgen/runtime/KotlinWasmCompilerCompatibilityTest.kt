package io.heapy.kwasm.bindgen.runtime

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class KotlinWasmCompilerCompatibilityTest {
    @Test
    fun linkedCompilerOutputsDecodeValidateInstantiateAndExecute() = runBlocking {
        val binaries = checkNotNull(
            System.getProperty(COMPATIBILITY_BINARIES_PROPERTY),
        ) {
            "$COMPATIBILITY_BINARIES_PROPERTY was not configured"
        }.split(File.pathSeparatorChar)
            .filter(String::isNotBlank)
            .map(::File)
        val versions = requiredProperty(COMPATIBILITY_VERSIONS_PROPERTY)
            .split(',')
            .map(String::trim)
            .filter(String::isNotBlank)
        val requiredVersions = requiredProperty(REQUIRED_VERSIONS_PROPERTY)
            .split(',')
            .map(String::trim)
            .filter(String::isNotBlank)

        assertTrue(binaries.isNotEmpty(), "at least the current compiler output is required")
        assertEquals(
            binaries.size,
            versions.size,
            "every Kotlin/Wasm compatibility binary must have one compiler-version label",
        )
        assertEquals(
            versions.size,
            versions.toSet().size,
            "Kotlin/Wasm compiler-version rows must be unique",
        )
        assertEquals(
            requiredVersions,
            versions,
            "configured Kotlin/Wasm rows do not match the required compiler gate",
        )
        assertEquals(
            binaries.size,
            binaries.map { it.canonicalFile }.toSet().size,
            "Kotlin/Wasm compiler rows must use distinct binary files",
        )

        val executedVersions = mutableListOf<String>()
        versions.zip(binaries).forEach { (version, binary) ->
            assertTrue(binary.isFile, "Kotlin/Wasm compatibility binary is missing: $binary")
            CompilerGuest.execute(
                version, binary.name, binary.readBytes(),
                java.lang.Boolean.getBoolean("kwasm.profileGuestHeap"),
                requiredProperty("kwasm.guestCodeSamples").toInt(),
            )
            executedVersions += version
            println("$PASS_MARKER compiler=$version")
        }
        assertEquals(requiredVersions, executedVersions)
    }

    private fun requiredProperty(name: String): String =
        checkNotNull(System.getProperty(name)) { "$name was not configured" }

    private companion object {
        const val COMPATIBILITY_BINARIES_PROPERTY: String =
            "kwasm.kotlin.wasm.compatibility.binaries"
        const val COMPATIBILITY_VERSIONS_PROPERTY: String =
            "kwasm.kotlin.wasm.compatibility.versions"
        const val REQUIRED_VERSIONS_PROPERTY: String =
            "kwasm.kotlin.wasm.compatibility.required.versions"
        const val PASS_MARKER: String =
            "KWASM_KOTLIN_WASM_COMPATIBILITY_PASS"
    }
}
