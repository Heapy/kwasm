package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertFalse

class InterpreterPlatformSelectionManagedTest {
    @Test
    fun managedTargetsResolveDirectCallsFromTheModule() {
        assertFalse(USE_FLAT_DIRECT_CALL_METADATA)
    }
}
