package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertTrue

class InterpreterPlatformSelectionJvmTest {
    @Test
    fun jvmSeparatesReadOnlyFunctionsFromPlansWithStoresAndCalls() {
        assertTrue(USE_SEPARATE_I32_READ_LOOP)
    }
}
