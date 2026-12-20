package io.heapy.kwasm

import kotlin.test.Test
import kotlinx.coroutines.runBlocking

class RegisterControlDifferentialJvmTest {
    @Test
    fun additionalLoadChainSeeds(): Unit = runBlocking {
        checkLoadChains(64 until 1_024)
    }

    @Test
    fun additionalLoadExpressionSeeds(): Unit = runBlocking {
        checkLoadExpressions(64 until 1_024)
    }

    @Test
    fun additionalArithmeticChainSeeds(): Unit = runBlocking {
        checkArithmeticChains(64 until 1_024)
    }

    @Test
    fun additionalIntegerExpressionSeeds(): Unit = runBlocking {
        checkIntegerExpressions(64 until 1_024)
    }

    @Test
    fun additionalGlobalProgramSeeds(): Unit = runBlocking {
        checkGlobalPrograms(64 until 1_024)
    }

    @Test
    fun additionalMixedExpressionSeeds(): Unit = runBlocking {
        checkMixedPrograms(64 until 1_024)
    }

    @Test
    fun additionalLoopArgumentAndLocalAliasSeeds(): Unit = runBlocking {
        checkI32Joins(64 until 1_024)
    }

    @Test
    fun additionalBranchAndRecursionSeeds(): Unit = runBlocking {
        checkI32Programs(128 until 2_048)
    }
}
