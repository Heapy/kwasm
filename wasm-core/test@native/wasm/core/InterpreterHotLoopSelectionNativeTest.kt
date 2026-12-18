package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InterpreterHotLoopSelectionNativeTest {
    @Test
    fun nativeSelectsBitExtraction() {
        assertFalse(USE_TWO_SLOT_I32_EXPRESSION_PLAN)
        assertTrue(USE_I32_BIT_EXTRACTION)
    }
}
