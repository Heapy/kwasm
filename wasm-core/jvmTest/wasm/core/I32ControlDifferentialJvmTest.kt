package io.heapy.kwasm

import kotlin.test.Test
import kotlinx.coroutines.runBlocking

class I32ControlDifferentialJvmTest {
    @Test
    fun additionalBranchAndRecursionSeeds(): Unit = runBlocking {
        checkI32Programs(128 until 2_048)
    }
}
