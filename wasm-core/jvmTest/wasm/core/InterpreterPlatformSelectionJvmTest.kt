package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertTrue

class InterpreterPlatformSelectionJvmTest {
    @Test
    fun jvmFoldsUnsignedShiftsWithConstantMasks() {
        assertTrue(USE_I32_BIT_EXTRACTION)
    }
}
