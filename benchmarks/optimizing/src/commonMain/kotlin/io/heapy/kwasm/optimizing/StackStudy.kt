package io.heapy.kwasm.optimizing

import io.heapy.kwasm.*
import io.heapy.kwasm.benchmarks.study.studyBytes
import io.heapy.kwasm.binary.Module
import kotlinx.coroutines.runBlocking

private data class Outcome(
    val value: Int?,
    val trap: TrapKind?,
    val stack: List<GuestStackFrame>,
    val charge: Long,
)

/** Count complete calls and exits separately from timing. The stepped path is the oracle for each limit. */
internal fun checkRecursiveCalls(): Unit = runBlocking {
    val module = Module.decode(studyBytes("fib"))
    val hash = module.encodedSha256().toHexString()
    val policies = listOf("source", "vm", "terminal", "recursive")
    println("sha256,limit,policy,input,result,trap,frames,pcs,fuel,functions,registerEntries,entries,paid,exits")
    suspend fun evaluate(limit: String, limits: ExecutionLimits, policy: String, input: Int): Outcome {
        val store = Store(StoreConfig(
            fuelEnabled = true, initialFuel = Long.MAX_VALUE, limits = limits,
            instructionCosts = if (policy == "source") InstructionCostTable { 1L } else null,
        ))
        try {
            if (policy != "source") installation(policy, false)?.invoke(module, store)
            val instance = Instance.instantiate(store, module)
            store.enableProfiling()
            val observed = try {
                val value = instance.invoke("fib", listOf(Value.I32(input))).single() as Value.I32
                Outcome(value.v, null, emptyList(), Long.MAX_VALUE - store.fuel)
            } catch (failure: WasmTrap) {
                Outcome(null, failure.kind, failure.guestStack, Long.MAX_VALUE - store.fuel)
            }
            val profile = checkNotNull(store.executionProfile())
            val code = store.compiledStats()
            if (policy.startsWith("recursive")) {
                check(code != null && code.entries > 0 && code.exits > 0 && code.instructions > 0) { "$limit $policy $code" }
                check(code.entries == code.completions + code.exits)
            } else check(code == null)
            if (limit == "exact" && policy in listOf("vm", "terminal")) check(profile.registerEntries > 0L)
            println(listOf(
                hash, limit, policy, input, observed.value ?: "", observed.trap?.name ?: "", observed.stack.size,
                observed.stack.joinToString(" ") { "${it.functionIndex}/${it.instructionIndex}" },
                observed.charge, profile.functions, profile.registerEntries,
                code?.entries ?: 0, code?.instructions ?: 0, code?.exits ?: 0,
            ).joinToString(","))
            return observed
        } finally {
            store.cancel()
        }
    }

    suspend fun checkLimit(name: String, limits: ExecutionLimits, input: Int, kind: TrapKind?) {
        val baseline = evaluate(name, limits, policies.first(), input)
        check(baseline.trap == kind)
        if (kind == null) check(baseline.value == 832_040 && baseline.stack.isEmpty())
        else check(baseline.stack.isNotEmpty())
        for (policy in policies.drop(1)) {
            val result = evaluate(name, limits, policy, input)
            check(result == baseline) { "$name $policy $result, stepped $baseline" }
        }
    }
    checkLimit("frames", ExecutionLimits(maxFrames = 29), 30, TrapKind.CALL_STACK_EXHAUSTED)
    checkLimit("locals", ExecutionLimits(maxLocalStackSlots = 29), 30, TrapKind.CALL_STACK_EXHAUSTED)
    checkLimit("operands", ExecutionLimits(maxValueStackSlots = 4), 10, TrapKind.STACK_EXHAUSTED)
    checkLimit("exact", ExecutionLimits(maxFrames = 30, maxLocalStackSlots = 30), 30, null)
}
