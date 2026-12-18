package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import kotlin.test.assertEquals

/** Count actual source instructions and entries in a separate, untimed scalar run. */
internal class GuestExecutionProfile(module: Module) : InstructionCostTable, ExecutionListener {
    private val opcodes = LongArray(1 shl 16)
    private val calls = LongArray(module.importedFunctionCount + module.functions.size)

    override fun cost(instruction: Instr): Long {
        opcodes[instruction.opcode]++
        return 1
    }

    override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
        calls[functionIndex]++
    }

    fun report(consumed: Long) {
        assertEquals(opcodes.sum(), consumed)
        val hotOps = opcodes.top().joinToString(",") { "0x${it.toString(16)}=${opcodes[it]}" }
        val hotCalls = calls.top().joinToString(",") { "$it=${calls[it]}" }
        println("KWASM_GUEST_PARITY instructions=$consumed calls=${calls.sum()} " +
            "hotOpcodes=$hotOps hotFunctions=$hotCalls")
    }

    private fun LongArray.top(): List<Int> =
        indices.filter { this[it] != 0L }.sortedByDescending { this[it] }.take(10)
}
