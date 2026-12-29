package io.heapy.kwasm

/** Inclusive in the parent region's cost. Counters are enabled only by a profiling run. */
@InternalKwasmApi
public data class ProcedureStats(
    public val entries: Long,
    public val exits: Long,
    public val paid: Long,
    public val slots: Int,
)

/** One bounded level, shared by all top-level regions in a Store. No guest or memory reference. */
internal class ProcedureScratch {
    var slots = LongArray(0)
    var pending: CompiledPoint? = null
    var function = -1
    var caller: FunctionCounters? = null
    var start = 0L
    var paid = 0L
    var entries = 0L
    var exits = 0L

    fun stats() = ProcedureStats(entries, exits, paid, slots.size)
}
