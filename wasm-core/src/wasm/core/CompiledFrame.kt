package io.heapy.kwasm

import io.heapy.kwasm.ir.VectorInterrupt

/**
 * One scratch frame per store. A generated method may hold raw memory only during [CompiledCode.run].
 * No binding survives re-entry into guest or host code, a grow, or a suspended invocation.
 */
@InternalKwasmApi
public class CompiledFrame internal constructor(private val store: Store) {
    public var slots: LongArray = LongArray(0)
        private set
    public var byteSize: Long = 0
        private set
    internal var procedure: ProcedureScratch? = null
        private set
    private var roots: ManagedFrame? = null
    public val managed: ManagedFrame get() = checkNotNull(roots)
    internal fun releaseReferences() { roots?.clear() }

    private var bytes: ByteArray? = null
    private var instance: Instance? = null
    private var owner: FunctionCounters? = null
    internal var onBackedge: (() -> Unit)? = null
    internal var onCall: (() -> Unit)? = null
    private var bound = 0
    private var stackBase = 0
    private val interval = store.config.checkpointInterval
    private val metered = store.config.fuelEnabled
    private val checked = store.config.checkpointMode == CheckpointMode.Enabled
    private val signals = store.controller.signals
    private val meter = store.meter
    private var entries = 0L
    private var completions = 0L
    private var backedges = 0L
    internal var instructions = 0L
        private set
    private var refused = 0L

    internal fun stats() = CompiledStats(entries, completions, entries - completions, backedges, instructions, refused,
        roots?.stats(), procedure?.stats())

    internal fun invoke(
        region: CompiledRegion, block: Int, call: GuestCallFrame, base: Int, point: CompiledPoint, sites: ManagedSites?,
    ): Int {
        val layout = region.layout
        val operands = point.stack.length
        val memory = if (layout.memory) call.instance.memories[0] else null
        if (checked && meter.remaining <= layout.cost || memory != null && !memory.contiguous ||
            layout.peak > store.config.limits.maxValueStackSlots - base ||
            store.stack.values.size != base + operands || layout.locals != call.localCount
        ) {
            refused++
            return CompiledCode.UNAVAILABLE
        }
        val count = layout.locals + layout.peak
        if (slots.size < count) slots = LongArray(count)
        val stack = store.stack
        if (sites == null) {
            for (i in 0 until layout.locals) slots[i] = stack.locals.numericBits(call.localsBase + i)
            for (i in 0 until operands) slots[layout.locals + i] = stack.values.numericBits(base + i)
        } else {
            val managed = roots ?: ManagedFrame(this, store).also { roots = it }
            managed.enter(sites, call, base, point.stack, count)
        }
        stackBase = base
        bound = layout.cost
        bytes = memory?.buffer
        byteSize = memory?.byteSize ?: 0L
        instance = call.instance
        owner = signals.counters?.owner(call)
        try {
            val result = region.code.run(this, block)
            if (result == CompiledCode.UNAVAILABLE) refused++ else {
                entries++
                if (result == 0) completions++
            }
            return result
        } finally {
            bytes = null
            instance = null
            owner = null
            procedure?.caller = null
        }
    }

    /** On refusal the entire branch, including its arguments, is still unpaid. */
    public fun backedge(cost: Int): Boolean {
        if (checked) onBackedge?.invoke()
        if (!checkpoint(cost)) return false
        backedges++
        owner?.let { it.backedges++ }
        return true
    }

    /** A different instance, including one made from the same bytes, must dispatch through the table. */
    public fun matchesTable(table: Int, slot: Int, function: Int): Boolean {
        val current = instance!!
        val entries = current.tables[table]
        if (slot !in 0 until entries.size) return false
        val target = entries.get(slot) as? Value.Ref.Func ?: return false
        return target.index == function && target.owner === current
    }

    /** A guard miss leaves the import unpaid, including opaque host code with the same Wasm signature. */
    public fun constantI32Import(cost: Int, function: Int): Value.I32? {
        if (store.gcHeap.guard != null) return null
        val binding = instance!!.imports.functions[function] as? HostImport ?: return null
        val result = binding.constantI32 ?: return null
        return if (checkpoint(cost)) result else null
    }

    /** Commit only the call. The inlined leaf must be non-suspending and proven trap free. */
    public fun enterLeaf(cost: Int, function: Int, locals: Int, peak: Int): Boolean {
        if (checked) onCall?.invoke()
        val limits = store.config.limits
        val stack = store.stack
        if (stack.frames.size >= limits.maxFrames || locals > limits.maxLocalStackSlots - stack.locals.size ||
            peak > limits.maxValueStackSlots - stackBase || !checkpoint(cost)
        ) return false
        signals.counters?.let {
            val module = instance!!.module
            it.select(module.functions[function - module.importedFunctionCount].body).entries++
        }
        return true
    }

    /**
     * Start a nonrecursive numeric callee. The caller keeps its values in generated
     * locals. Its bound includes the largest possible callee slice plus the return suffix.
     */
    public fun enterProcedure(cost: Int, prefix: Int, layout: CompiledLayout): LongArray? {
        if (!enterLeaf(cost, layout.function, layout.locals, prefix + layout.peak)) return null
        val scratch = procedure ?: ProcedureScratch().also { procedure = it }
        val count = layout.locals + layout.peak
        if (scratch.slots.size < count) scratch.slots = LongArray(count)
        signals.counters?.let {
            val module = instance!!.module
            scratch.caller = owner
            owner = it.select(module.functions[layout.function - module.importedFunctionCount].body)
            scratch.entries++
            scratch.start = instructions
        }
        return scratch.slots
    }

    /** The child has already charged its own suffix. The caller may now return its spill number directly. */
    public fun finishProcedure(layout: CompiledLayout, exit: Int) {
        val scratch = checkNotNull(procedure)
        if (signals.counters != null) {
            owner = scratch.caller
            scratch.paid += instructions - scratch.start
            if (exit != 0) scratch.exits++
        }
        if (exit != 0) {
            scratch.function = layout.function
            scratch.pending = layout.exits[exit - 1]
        }
    }

    /** Settle the already checked read through its last nested call. */
    internal fun enterRead(cost: Int, through: Int): Boolean {
        if (checked) onCall?.invoke()
        if (!checkpoint(cost)) return false
        if (through != 0) {
            if (checked) {
                meter.remaining -= through
                meter.arrive(beforeInstruction = false)
                meter.renew()
            }
            instructions += through
        }
        return true
    }

    private fun checkpoint(cost: Int): Boolean {
        if (checked) {
            if (signals.pending) return false
            if (metered) {
                if (meter.tryRegisterCheckpoint(interval - meter.remaining + cost, bound) < 0) return false
            } else meter.remaining = interval
        }
        instructions += cost
        return true
    }

    public fun leave(cost: Int, exit: Int = 0): Int {
        if (checked) meter.remaining -= cost
        instructions += cost
        return exit
    }

    /** Borrow only for a proven access during this invocation. Never retain a pin on return. */
    public val contiguousBytes: ByteArray? get() = bytes

    /** Reset a foreign signal flag before sampling [pending]. Each store owns its flag. */
    public fun interrupt(create: () -> VectorInterrupt): VectorInterrupt =
        signals.compiledInterrupt ?: create().also { signals.compiledInterrupt = it }

    public val pending: Boolean get() = checked && signals.pending

    internal fun iterationLimit(cost: Int, count: Int): Int {
        if (!checked) return count
        if (onBackedge != null) return 1
        if (!metered) return count
        // Every taken branch must leave strictly more than the maximum next slice cost.
        val paid = (meter.loopAllowance - bound - 1) / cost
        return minOf(count.toLong(), paid + 1).toInt()
    }

    internal fun commitLoop(cost: Int, paid: Int, interrupted: Boolean) {
        if (paid > 0) {
            val charge = cost.toLong() * paid
            if (checked) meter.commitLoop(charge, bound)
            instructions += charge
            backedges += paid
            owner?.let { it.backedges += paid }
        }
        if (checked && interrupted) onBackedge?.invoke()
    }

    /** Multiple guest global indices can name the same imported cell. Check the current binding. */
    public val independentGlobals: Boolean get() = instance!!.imports.aliases.globals.isEmpty()

    public fun globalI32(index: Int): Int = (instance!!.globals[index].value as Value.I32).v
    public fun globalI64(index: Int): Long = (instance!!.globals[index].value as Value.I64).v
    public fun setGlobalI32(index: Int, value: Int): Unit = instance!!.globals[index].set(Value.I32(value))
    public fun setGlobalI64(index: Int, value: Long): Unit = instance!!.globals[index].set(Value.I64(value))

    /** Code must prove the unsigned address plus the complete access extent against [byteSize] first. */
    public fun load8(address: Int): Int = bytes!![address].toInt() and 255
    public fun load16(address: Int): Int = bytes!!.readHalfWord(address)
    public fun load32(address: Int): Int = bytes!!.readWord(address)
    public fun load64(address: Int): Long = bytes!!.readDoubleWord(address)
    public fun store8(address: Int, value: Int) { bytes!![address] = value.toByte() }
    public fun store16(address: Int, value: Int): Unit = bytes!!.writeHalfWord(address, value)
    public fun store32(address: Int, value: Int): Unit = bytes!!.writeWord(address, value)
    public fun store64(address: Int, value: Long): Unit = bytes!!.writeDoubleWord(address, value)
}
