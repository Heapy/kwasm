package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.Instr

internal enum class CorpusMode {
    Default,
    Stepped,
    Deterministic;

    fun store(coverage: OpcodeCoverage? = null, threaded: Boolean = false): Store = Store(StoreConfig(
        // Exhaustion tests must reach a guest limit before exhausting the host.
        limits = ExecutionLimits(maxFrames = 4096),
        canonicalizeNaNs = this == Deterministic,
        fuelEnabled = this == Stepped || threaded,
        initialFuel = if (this == Stepped || threaded) Long.MAX_VALUE else 0L,
        // Force one source instruction at a time, even in hot loops.
        instructionCosts = if (this == Stepped) coverage ?: InstructionCostTable { 1L } else null,
    ))
}

/** Record instructions reached by the source interpreter, including ones that trap. */
internal class OpcodeCoverage : InstructionCostTable {
    private val seen = BooleanArray(0x15000)

    override fun cost(instruction: Instr): Long {
        seen[instruction.opcode] = true
        return 1L
    }

    fun report(source: String = "stepped") {
        val codes = seen.indices.filter { seen[it] }
        println("kwasm $source opcodes: " + codes.joinToString(" ") { it.toString(16) })
    }
}
