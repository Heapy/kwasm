package io.heapy.kwasm

import io.heapy.kwasm.binary.BodyId
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.RegisterPlan
import kotlin.concurrent.Volatile

/** An absolute function and a path from its entry. Negative PCs select the else arm. */
@InternalKwasmApi
public data class RegionId(public val function: Int, public val path: List<Int>)

@InternalKwasmApi
public data class RegionPoint(public val body: RegionId, public val pc: Int, public val opcode: Int)

/** A target from another module has no meaningful local function index. */
@InternalKwasmApi
public data class ObservedTarget(public val function: Int?, public val sameInstance: Boolean)

@InternalKwasmApi
public enum class GuardFailure { Target, NoPlan, Read, Capacity, Checkpoint }

@InternalKwasmApi
public data class RegionCall(
    public val point: RegionPoint,
    public val targets: Map<ObservedTarget, Long>,
    public val overflow: Long,
    public val checks: Long = 0,
    public val misses: Map<GuardFailure, Long> = emptyMap(),
)

@InternalKwasmApi
public enum class RegionTier { Source, Register, Inline, Indexed, IndexedStore, Compiled }

@InternalKwasmApi
public data class RegionStats(
    public val region: RegionId,
    public val tier: RegionTier,
    public val noPlan: Long,
    public val refused: Long,
    public val entries: Long,
    public val completed: Long,
    public val paid: Long,
    public val exits: Map<RegionPoint, Long>,
    /** Bucket zero counts zero work, bucket n covers [2^(n-1), 2^n). */
    public val lengths: Map<Int, Long>,
)

@InternalKwasmApi
public data class RegionProfile(
    public val moduleSha256: String,
    public val regions: List<RegionStats>,
    public val calls: List<RegionCall>,
    public val overflowEvents: Long,
    public val overflowPaid: Long,
)

private const val MAX_PATH = 128

private fun GuestCallFrame.position(depth: Int): RegionId {
    val path = List(depth) { i ->
        val control = controls[i]
        val pc = control.pc - 1
        val op = control.body.getOrNull(pc)
        if (op is Instr.If && op.elseBody === controls[i + 1].body) pc.inv() else pc
    }
    return RegionId(functionIndex, path)
}

private fun GuestCallFrame.enclosing(): Int {
    var i = controls.lastIndex
    while (i > 0 && controls[i].kind != ControlKind.Loop) i--
    return i
}

private val GuestControlFrame.id: BodyId get() = (body as FrozenInstructions).id

private class Counts(val region: RegionId, val tier: RegionTier) {
    var noPlan = 0L
    var refused = 0L
    var entries = 0L
    var completed = 0L
    var paid = 0L
    val exits = mutableMapOf<RegionPoint, Long>()
    val lengths = mutableMapOf<Int, Long>()

    fun snapshot() = RegionStats(region, tier, noPlan, refused, entries, completed, paid, exits.toMap(), lengths.toMap())
}

private class Targets(val point: RegionPoint) {
    val counts = mutableMapOf<ObservedTarget, Long>()
    val misses = mutableMapOf<GuardFailure, Long>()
    var checks = 0L
    var overflow = 0L
}

/** Source counts are exclusive of callees and inner loops. Register and compiled runs
 * own all work up to publication, including inlined code. Never sum different runs. */
internal class RegionCounters(
    private val module: Module, private val stepped: Boolean, private val limit: Int, private val maxTargets: Int,
) {
    private val regions = Array(RegionTier.entries.size) { mutableMapOf<BodyId, Counts>() }
    private val calls = mutableMapOf<Long, Targets>()
    private var size = 0
    private var overflow = 0L
    private var dropped = 0L

    private fun reserve(depth: Int): Boolean {
        if (size >= limit || depth > MAX_PATH) {
            overflow++
            return false
        }
        size++
        return true
    }

    private fun select(frame: GuestCallFrame, depth: Int, tier: RegionTier): Counts? {
        val key = frame.controls[depth].id
        val table = regions[tier.ordinal]
        return table[key] ?: if (reserve(depth)) Counts(frame.position(depth), tier).also { table[key] = it } else null
    }

    fun paid(frame: GuestCallFrame, control: GuestControlFrame, pc: Int) {
        if (frame.instance.module !== module) return
        val depth = frame.enclosing()
        val row = select(frame, depth, RegionTier.Source)
        if (row == null) dropped++ else {
            if (pc == 0 && control === frame.controls[depth]) row.entries++
            row.paid++
        }
    }

    fun finish(frame: GuestCallFrame, control: GuestControlFrame) {
        if (!stepped || frame.instance.module !== module || control.body.isEmpty()) return
        if (control.kind == ControlKind.Function || control.kind == ControlKind.Loop) {
            regions[RegionTier.Source.ordinal][control.id]?.let { it.completed++ }
        }
    }

    /** Every taken edge terminates one iteration of each loop it unwinds. */
    fun branch(frame: GuestCallFrame, targetDepth: Int) {
        if (!stepped || frame.instance.module !== module) return
        val at = frame.controls.last()
        for (i in frame.controls.lastIndex downTo targetDepth) {
            val control = frame.controls[i]
            if (control.kind != ControlKind.Loop) continue
            val row = regions[RegionTier.Source.ordinal][control.id] ?: continue
            if (i == targetDepth) row.completed++ else exit(row, frame, at.pc - 1)
        }
    }

    fun call(frame: GuestCallFrame, target: Instance, function: Int) {
        if (frame.instance.module !== module) return
        val control = frame.controls.last()
        val pc = control.pc - 1
        val key = (control.id.ordinal.toLong() shl 32) or pc.toUInt().toLong()
        val row = calls[key] ?: run {
            val depth = frame.controls.lastIndex
            if (!reserve(depth)) return
            Targets(RegionPoint(frame.position(depth), pc, control.body[pc].opcode)).also { calls[key] = it }
        }
        observe(row, ObservedTarget(function.takeIf { target.module === module }, target === frame.instance))
    }

    /** Successful guards bypass guest dispatch. Only dispatch records a target after a miss. */
    fun guard(instance: Instance, layout: CompiledLayout, exit: Int, failure: GuardFailure?, function: Int = -1) {
        if (instance.module !== module) return
        val point = layout.exits[exit - 1]
        val key = (point.body.toLong() shl 32) or point.pc.toUInt().toLong()
        val row = calls[key] ?: run {
            if (!reserve(layout.path.size + point.parents.size / 2)) return
            val path = layout.path.toMutableList()
            for (i in point.parents.indices step 2) path += point.parents[i]
            Targets(RegionPoint(RegionId(layout.function, path), point.pc, 0x14)).also { calls[key] = it }
        }
        row.checks++
        if (failure == null) observe(row, ObservedTarget(function, true))
        else row.misses[failure] = (row.misses[failure] ?: 0L) + 1
    }

    private fun observe(row: Targets, id: ObservedTarget) {
        val n = row.counts[id]
        if (n == null && row.counts.size >= maxTargets) {
            row.overflow++
            overflow++
        } else row.counts[id] = (n ?: 0) + 1
    }

    private fun record(row: Counts?, frame: GuestCallFrame, paid: Long, completed: Boolean) {
        if (row == null) {
            dropped += paid
            return
        }
        row.entries++
        row.paid += paid
        val bucket = Long.SIZE_BITS - paid.countLeadingZeroBits()
        row.lengths[bucket] = (row.lengths[bucket] ?: 0) + 1
        if (completed) {
            row.completed++
            return
        }
        exit(row, frame, frame.controls.last().pc)
    }

    private fun exit(row: Counts, frame: GuestCallFrame, pc: Int) {
        val control = frame.controls.last()
        if (frame.controls.lastIndex > MAX_PATH) {
            overflow++
            return
        }
        val point = RegionPoint(frame.position(frame.controls.lastIndex), pc, control.body.getOrNull(pc)?.opcode ?: -1)
        val n = row.exits[point]
        if (n != null || reserve(frame.controls.lastIndex)) row.exits[point] = (n ?: 0) + 1
    }

    fun unavailable(frame: GuestCallFrame, compiled: Boolean, noPlan: Boolean) {
        if (stepped || frame.instance.module !== module) return
        val tier = if (compiled) RegionTier.Compiled else RegionTier.Register
        val row = select(frame, frame.controls.lastIndex, tier) ?: return
        if (noPlan) row.noPlan++ else row.refused++
    }

    fun execute(plan: RegisterPlan, store: Store, frame: GuestCallFrame): Boolean {
        if (frame.instance.module !== module) return plan.execute(store, frame)
        val before = store.meter.consumed
        val start = store.code.registers.entries
        val row = select(frame, frame.controls.lastIndex, RegionTier.Register)
        val done = plan.execute(store, frame)
        if (store.code.registers.entries == start) row?.let { it.refused++ }
        else record(row, store.stack.frames.last(), store.meter.consumed - before, done)
        return done
    }

    fun direct(instance: Instance, function: Int, body: List<Instr>, paid: Int?, tier: RegionTier) {
        if (instance.module !== module) return
        val key = (body as FrozenInstructions).id
        val table = regions[tier.ordinal]
        val row = table[key] ?: if (reserve(0)) {
            Counts(RegionId(function, emptyList()), tier).also { table[key] = it }
        } else null
        if (paid == null) row?.let { it.refused++ }
        else record(row, instance.store.stack.frames.last(), paid.toLong(), true)
    }

    fun compiled(frame: GuestCallFrame, depth: Int, paid: Long, result: Int) {
        if (frame.instance.module !== module) return
        val row = select(frame, depth, RegionTier.Compiled)
        if (result == CompiledCode.UNAVAILABLE) row?.let { it.refused++ }
        else record(row, frame.instance.store.stack.frames.last(), paid, result == 0)
    }

    fun snapshot() = RegionProfile(
        module.encodedSha256().toHexString(), regions.flatMap { it.values.map(Counts::snapshot) },
        calls.values.map { RegionCall(it.point, it.counts.toMap(), it.overflow, it.checks, it.misses.toMap()) },
        overflow, dropped,
    )
}

@InternalKwasmApi
public data class RegionSamples(
    public val total: Long, public val overflow: Long,
    public val self: Map<RegionId, Long>, public val inclusive: Map<RegionId, Long>,
)

/** The sampling thread only sets a bit. The owner walks its own live frames at the next dispatch.
 * Long uninterrupted regions can bias this profile, so compare with host CPU samples. */
@InternalKwasmApi
public class RegionSampler internal constructor(private val module: Module, private val limit: Int) {
    @Volatile internal var requested: Boolean = false
        private set
    private val ids = mutableMapOf<BodyId, RegionId>()
    private val self = mutableMapOf<RegionId, Long>()
    private val inclusive = mutableMapOf<RegionId, Long>()
    private var total = 0L
    private var overflow = 0L

    public fun request() { requested = true }

    internal fun sample(stack: ExecutionStack) {
        requested = false
        total++
        val seen = mutableSetOf<RegionId>()
        for (i in stack.frames.lastIndex downTo 0) {
            val frame = stack.frames[i]
            if (frame.instance.module !== module) continue
            val inner = frame.enclosing()
            for (depth in inner downTo 0) {
                val control = frame.controls[depth]
                if (depth > 0 && control.kind != ControlKind.Loop) continue
                val id = ids[control.id] ?: if (ids.size >= limit || depth > MAX_PATH) {
                    overflow++
                    continue
                } else frame.position(depth).also { ids[control.id] = it }
                if (i == stack.frames.lastIndex && depth == inner) self[id] = (self[id] ?: 0) + 1
                if (seen.add(id)) inclusive[id] = (inclusive[id] ?: 0) + 1
            }
        }
    }

    internal fun snapshot(): RegionSamples = RegionSamples(total, overflow, self.toMap(), inclusive.toMap())
}
