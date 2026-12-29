package io.heapy.kwasm

import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.SlotKind
import io.heapy.kwasm.binary.functionTypeMatches
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.IndexedAccess
import io.heapy.kwasm.ir.InlinePlan
import io.heapy.kwasm.ir.indexedAccess
import io.heapy.kwasm.ir.inlinePlan
import io.heapy.kwasm.ir.scalarRoot

@InternalKwasmApi
public data class ManagedStats(
    public val operations: Long, public val readMisses: Long,
    public val checks: Long, public val targetMisses: Long, public val inlined: Long,
    public val retained: Int,
)

/** Store-local predictions. No actual reference, including a function owner, belongs in this cache. */
internal class ManagedSites(module: Module, val layout: CompiledLayout, val binding: ManagedLayout) {
    private val source: Array<Instr?>
    private val targets = IntArray(layout.exits.size) { -1 }
    private val plans = arrayOfNulls<InlinePlan>(layout.exits.size)

    init {
        require(binding.locals.length == layout.locals)
        val root = checkNotNull(module.scalarRoot(layout.function, layout.path.toList())).first
        require((root as FrozenInstructions).id.ordinal == layout.root)
        source = Array(layout.exits.size) { index ->
            val point = layout.exits[index]
            var body: List<Instr> = root
            for (i in point.parents.indices step 2) {
                val encoded = point.parents[i]
                body = when (val control = body[if (encoded < 0) encoded.inv() else encoded]) {
                    is Instr.If -> if (encoded < 0) control.elseBody else control.thenBody
                    is Instr.Loop -> control.body
                    is Instr.Block -> control.body
                    else -> error("invalid compiled control")
                }
            }
            require((body as FrozenInstructions).id.ordinal == point.body)
            body.getOrNull(point.pc)
        }
    }

    operator fun get(exit: Int): Instr = checkNotNull(source[exit - 1])

    /** A local function's declared type and code cannot change in the bound module. */
    fun resolve(module: Module, exit: Int, function: Int): Boolean {
        val slot = exit - 1
        val cached = targets[slot]
        if (cached >= 0) return cached == function
        val local = function - module.importedFunctionCount
        val fn = module.localFunctions.getOrNull(local) ?: return false
        val call = get(exit) as Instr.CallRef
        val actual = module.localFunctions.type(local)
        if (!functionTypeMatches(module, actual, module, module.functionTypeByTypeIndex(call.typeIndex))) return false
        targets[slot] = function
        if (binding.calls != ManagedCalls.Inline || actual.results.size != 1) return true
        // Every recognized leaf is a complete read. Other callees stay in the dispatcher.
        plans[slot] = when (actual.params.size) {
            // local.get [ref.cast [local.tee]] struct.get [return]
            1 -> if (fn.body.size in 2..5) {
                ExecutableBody(fn.body as FrozenInstructions).inlinePlan(fn.body, module) as? InlinePlan.Field
            } else null
            2 -> module.indexedAccess(function, fn.body)
            else -> null
        }
        return true
    }

    fun plan(exit: Int): InlinePlan? = plans[exit - 1]
}

/** Per-store roots in the same slot coordinates as the numeric registers. */
@InternalKwasmApi
public class ManagedFrame internal constructor(private val frame: CompiledFrame, private val store: Store) {
    public var references: Array<Value.Ref?> = emptyArray()
        private set
    public var scalar: Long = 0L
        private set
    public var reference: Value.Ref? = null
        private set
    private var instance: Instance? = null
    private var sites: ManagedSites? = null
    private var base = 0
    private var size = 0
    private var profiling = false
    private var operations = 0L
    private var readMisses = 0L
    private var checks = 0L
    private var targetMisses = 0L
    private var inlined = 0L

    internal fun stats(): ManagedStats? = if (!profiling) null else ManagedStats(
        operations, readMisses, checks, targetMisses, inlined,
        references.count { it != null } + (if (reference == null) 0 else 1) + (if (instance == null) 0 else 1),
    )

    internal fun enter(binding: ManagedSites, call: GuestCallFrame, base: Int, operands: String, count: Int) {
        if (references.size < count) references = arrayOfNulls(count)
        size = count
        instance = call.instance
        sites = binding
        profiling = store.controller.signals.counters?.regions != null
        this.base = base
        val locals = binding.binding.locals
        copy(store.stack.locals, call.localsBase, 0, locals)
        copy(store.stack.values, base, locals.length, operands)
    }

    private fun copy(input: RuntimeValueStack, start: Int, dest: Int, types: String) {
        for (i in types.indices) {
            if (types[i] == 'r') references[dest + i] = input[start + i] as Value.Ref
            else frame.slots[dest + i] = input.numericBits(start + i)
        }
    }

    internal fun publishLocals(call: GuestCallFrame) {
        val target = store.stack.locals
        val locals = sites!!.binding.locals
        for (i in locals.indices) {
            val slot = call.localsBase + i
            if (locals[i] == 'r') target[slot] = checkNotNull(references[i])
            else target.setNumericBits(slot, frame.slots[i])
        }
    }

    internal fun clear() {
        references.fill(null, 0, size)
        reference = null
        instance = null
        sites = null
        size = 0
    }

    /** Do not overwrite any input register until this succeeds. The VM owns every trapping PC. */
    public fun read(exit: Int, value: Value.Ref?, index: Int): Boolean {
        val module = instance!!.module
        if (profiling) operations++
        when (val op = sites!![exit]) {
            is Instr.RefNull -> reference = nullValue(op.heap, module)
            Instr.RefIsNull -> scalar = if (value!!.isNullRef()) 1L else 0L
            is Instr.RefTest -> scalar = if (value!!.matchesReference(op.targetType, module)) 1L else 0L
            is Instr.RefCast -> {
                if (op.descriptor || !value!!.matchesReference(op.targetType, module)) return miss()
                reference = value
            }
            is Instr.StructGet -> {
                val struct = (value as? Value.Ref.Gc)?.value as? StructObject ?: return miss()
                get(struct, op.fieldIndex, op.extension == Instr.PackedExtension.Signed)
            }
            Instr.ArrayLen -> {
                val array = (value as? Value.Ref.Gc)?.value as? ArrayObject ?: return miss()
                scalar = array.size.toLong()
            }
            is Instr.ArrayGet -> {
                val array = (value as? Value.Ref.Gc)?.value as? ArrayObject ?: return miss()
                if (!array.containsIndex(index)) return miss()
                get(array, index, op.extension == Instr.PackedExtension.Signed)
            }
            else -> error("invalid compiled read at exit $exit")
        }
        return true
    }

    private fun get(obj: GcObject, index: Int, signed: Boolean) {
        val kind = obj.kind(index)
        if (kind == SlotKind.REF) reference = obj.reference(index)
        else scalar = obj.integerBits(index, kind, signed)
    }

    private fun miss(): Boolean {
        if (profiling) readMisses++
        return false
    }

    private fun decline(exit: Int, cause: GuardFailure): Int {
        if (profiling) {
            if (cause == GuardFailure.Target) targetMisses++
            store.controller.signals.counters?.regions?.guard(instance!!, sites!!.layout, exit, cause)
        }
        return -1
    }

    /** Return the still uncharged leaf suffix, or -1 before charging or consuming any argument. */
    public fun call(
        exit: Int, cost: Int, prefix: Int, target: Value.Ref?, receiver: Value.Ref?, index: Int,
    ): Int {
        val current = instance!!
        val module = current.module
        val sites = sites!!
        if (profiling) checks++
        if (target !is Value.Ref.Func || target.owner !== current || target.index < 0 ||
            !sites.resolve(module, exit, target.index)
        ) {
            return decline(exit, GuardFailure.Target)
        }
        val plan = sites.plan(exit) ?: return decline(exit, GuardFailure.NoPlan)
        val value = receiver as? Value.Ref.Gc ?: return decline(exit, GuardFailure.Read)
        val local = target.index - module.importedFunctionCount
        val fn = module.localFunctions[local]
        val through = when (plan) {
            is IndexedAccess -> {
                if (!plan.fits(store, base + prefix)) return decline(exit, GuardFailure.Capacity)
                val array = current.guardedArray(plan, value, index) ?: return decline(exit, GuardFailure.Read)
                get(array, plan.address(value, index), plan.signed)
                plan.lastCall
            }
            is InlinePlan.Field -> {
                val limits = store.config.limits
                val stack = store.stack
                if (stack.frames.size >= limits.maxFrames ||
                    1 + fn.locals.size > limits.maxLocalStackSlots - stack.locals.size ||
                    base + prefix >= limits.maxValueStackSlots
                ) return decline(exit, GuardFailure.Capacity)
                val struct = value.value as? StructObject ?: return decline(exit, GuardFailure.Read)
                if (plan.cast != null && !value.matchesReference(plan.cast, module)) return decline(exit, GuardFailure.Read)
                get(struct, plan.index, plan.signed)
                0
            }
            else -> return decline(exit, GuardFailure.NoPlan)
        }
        if (!frame.enterRead(cost, through)) return decline(exit, GuardFailure.Checkpoint)
        if (profiling) {
            inlined++
            store.controller.signals.counters?.regions?.guard(current, sites.layout, exit, null, target.index)
        }
        store.controller.signals.counters?.let {
            it.select(fn.body).entries++
            if (plan is IndexedAccess) current.countNestedCalls(plan)
        }
        return plan.cost - through
    }
}
