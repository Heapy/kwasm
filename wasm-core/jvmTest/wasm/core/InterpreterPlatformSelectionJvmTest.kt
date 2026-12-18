package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InterpreterPlatformSelectionJvmTest {
    @Test
    fun jvmFoldsUnsignedShiftsWithConstantMasks() {
        assertTrue(USE_I32_BIT_EXTRACTION)
    }

    @Test
    fun onlyArm64UsesTheSeparateReadLoop() {
        assertTrue(preferSeparateReadLoop("arm64"))
        assertTrue(preferSeparateReadLoop("aarch64"))
        assertTrue(preferSeparateReadLoop("AARCH64"))
        for (arch in listOf(null, "", "arm", "amd64", "x86_64", "x86", "riscv64")) {
            assertFalse(preferSeparateReadLoop(arch), "architecture = $arch")
        }
        assertEquals(preferSeparateReadLoop(System.getProperty("os.arch")), USE_SEPARATE_I32_READ_LOOP)
    }
}
