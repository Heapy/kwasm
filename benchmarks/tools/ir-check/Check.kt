import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleDecoder
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.SourcePosition
import io.heapy.kwasm.binary.isValueSubtype
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.InlinePlan
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.RegisterPlan
import io.heapy.kwasm.ir.ScalarGraph
import io.heapy.kwasm.ir.ScalarLabel
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue
import io.heapy.kwasm.ir.VectorBinding
import io.heapy.kwasm.ir.VectorCopy
import io.heapy.kwasm.ir.VectorFill
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorLoopCompiler
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.inlinePlan
import io.heapy.kwasm.ir.lower
import io.heapy.kwasm.ir.lowerScalarBody
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.registerTag
import io.heapy.kwasm.ir.scalarFlow
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.verifyStackMaps
import io.heapy.kwasm.ir.visitStackMaps

/** Exercise even cold paths, without linking an instance or depending on the runtime. */
fun main(args: Array<String>) {
    // Like the TCK, accept legal memory64 and table64 declarations beyond host allocation limits.
    // This scan never instantiates the module.
    val limits = ModuleValidationLimits()
    for (path in args) {
        val module = ModuleDecoder(ByteReader(PlatformBinary.read(path)), limits).decodeWithTableLimit(ULong.MAX_VALUE)
        Scan(module).run(path.substringAfterLast('/'))
    }
}

private class Body(
    val code: List<Instr>,
    val kind: ControlKind? = null,
    val type: BlockType = BlockType.Empty,
)

private class Scan(private val module: Module) {
    private var bodies = 0
    private var maps = 0
    private var managed = 0
    private var terminalPlans = 0
    private var terminalFlows = 0
    private var managedRows = 0
    private var managedCalls = 0
    private var referenceFingerprint = 0L
    private var graphs = 0
    private var rows = 0
    private var omitted = 0
    private var joins = 0
    private var ssaFingerprint = 0L
    private var plans = 0
    private var mixed = 0
    private var direct = 0
    private var inlineCandidates = 0
    private var loadTrees = 0
    private var globalPlans = 0
    private var globalWriters = 0
    private var kernels = 0
    private var loops = 0
    private var eligibleLoops = 0
    private var blocks = 0
    private var naturalLoops = 0
    private var edges = 0
    private val words = IntArray(4)
    private val fused = IntArray(4)
    private val transfers = IntArray(4)
    private var fingerprint = 0L

    private fun mix(word: Long) {
        fingerprint = fingerprint * 1_000_003 + word
    }

    fun run(name: String) {
        module.functions.forEachIndexed { index, function ->
            val fn = index + module.importedFunctionCount
            val points = mutableListOf<SourcePosition>()
            val pending = ArrayDeque<Body>()
            pending.add(Body(function.body, ControlKind.Function))
            while (pending.isNotEmpty()) {
                val body = pending.removeFirst()
                val source = body.code
                val ir = ExecutableBody(source as FrozenInstructions)
                if (body.kind == ControlKind.Function) {
                    ir.inlinePlan(source, module)?.let {
                        if (it is InlinePlan.FieldIfNull && it.throughLastCall != 0) {
                            check(it.throughLastCall in 9..10)
                            check(it.cost - it.throughLastCall in 2..4)
                            check(it.testGetter == ir[1].immediate && it.valueGetter == ir[6].immediate)
                            mix(it.throughLastCall.toLong())
                        } else check(it.cost in 1..source.size + 1)
                        inlineCandidates++
                        mix(it.cost.toLong())
                        mix(it.results.toLong())
                    }
                }
                bodies++
                for (pc in 0..source.size) points += sourcePosition(fn, source, pc)
                for ((pc, op) in source.withIndex()) {
                    check(ir[pc] == lower(op)) { "inconsistent IR at function $fn, PC $pc" }
                    mix(ir[pc].bits)
                    when (op) {
                        is Instr.If -> {
                            pending.add(Body(op.thenBody))
                            pending.add(Body(op.elseBody))
                        }
                        is Instr.Loop -> {
                            loops++
                            pending.add(Body(op.body, ControlKind.Loop, op.blockType))
                        }
                        is Instr.Block -> pending.add(Body(op.body))
                        is Instr.TryTable -> pending.add(Body(op.body))
                        is Instr.LegacyTry -> {
                            pending.add(Body(op.body))
                            for (clause in op.catches) pending.add(Body(clause.body))
                            op.catchAll?.let { pending.add(Body(it)) }
                        }
                        else -> Unit
                    }
                }
                if (body.kind != null && source.isNotEmpty()) checkPlans(fn, body, ir)
            }
            val seen = BooleanArray(points.size)
            module.visitStackMaps(points) { i, map ->
                check(!seen[i] && map.position == points[i])
                seen[i] = true
                mix(i.toLong())
                mix(map.controls.size.toLong())
                mix(if (map.reachable) 1 else 0)
                for (operand in map.operands) mix(operand?.registerTag?.toLong() ?: -1)
            }
            check(seen.all { it })
            maps += seen.size
        }
        println(
            "$name functions=${module.functions.size} bodies=$bodies maps=$maps plans=$plans mixed=$mixed direct=$direct " +
                "graphs=$graphs rows=$rows omitted=$omitted joins=$joins ssa=${ssaFingerprint.toULong().toString(16)} " +
                "inlineCandidates=$inlineCandidates loadTrees=$loadTrees globalPlans=$globalPlans globalWriters=$globalWriters " +
                "kernels=$kernels loops=$loops eligibleLoops=$eligibleLoops words=${words.joinToString(",")} fused=${fused.joinToString(",")} acc=${transfers.joinToString(",")} " +
                "blocks=$blocks edges=$edges naturalLoops=$naturalLoops fingerprint=${fingerprint.toULong().toString(16)} " +
                "managed=$managed managedRows=$managedRows managedCalls=$managedCalls refs=${referenceFingerprint.toULong().toString(16)} " +
                "terminalPlans=$terminalPlans terminalFlows=$terminalFlows",
        )
    }

    private fun checkKernels(fn: Int, body: Body, ir: ExecutableBody) {
        val compiler = VectorCompiler { VectorKernel { _, _ -> error("planning only") } }
        fun plan(cache: ExecutableBody?) = module.planRegisterBody(
            fn, body.code, checkNotNull(body.kind), cache, foldExtraction = true, loopType = body.type,
            superinstructions = true, vectorCompiler = compiler,
            loopCompiler = VectorLoopCompiler { VectorLoopKernel { _, _, _, _ -> error("planning only") } },
        )
        val eager = plan(ir)
        val lazy = plan(null)
        check((eager == null) == (lazy == null))
        if (eager == null) return
        checkNotNull(lazy)
        val specs = eager.kernels?.map { it.spec }
        check(specs == lazy.kernels?.map { it.spec })
        if (specs == null) return
        val regions = eager.kernels.mapNotNull { (it as? VectorBinding.Loop)?.region }
        check(regions == lazy.kernels?.mapNotNull { (it as? VectorBinding.Loop)?.region })
        // A loop may also appear inside its parent plan. Count each source loop once.
        if (body.kind == ControlKind.Loop && regions.any { it.headerOffset == 0 }) eligibleLoops++
        for (region in regions) {
            mix(region.pointer.toLong())
            mix(region.pointerName.toLong())
            mix(region.nextName.toLong())
            mix(region.limit.toLong())
            mix(if (region.immediate) 1 else 0)
            mix(region.headerOffset.toLong())
            mix(region.cost.toLong())
            mix(region.prefix.toLong())
        }
        eager.verifyStackMaps(module, fn)
        lazy.verifyStackMaps(module, fn)
        check(eager.code.contentEquals(lazy.code) && eager.sites.size == lazy.sites.size)
        for (word in eager.code) mix(word.toLong())
        for (row in eager.sites.indices) {
            check(eager.sites[row] == lazy.sites[row] && eager.scopes[row].body === lazy.scopes[row].body)
            mix(eager.sites[row].bits)
            mix((eager.scopes[row].body as FrozenInstructions).id.ordinal.toLong())
        }
        kernels += specs.size
        for (spec in specs) {
            when (spec) {
                is VectorKernelSpec -> {
                    mix(spec.operation.subOpcode.toLong())
                    mix(spec.left.toLong())
                    mix(spec.right.toLong())
                }
                is VectorCopy -> mix(spec.source.toLong())
                is VectorFill -> {
                    mix(spec.low)
                    mix(spec.high)
                }
            }
            mix(spec.output.toLong())
        }
    }

    private fun checkReferences(fn: Int, body: Body) {
        fun flow(cached: Boolean) = module.scalarFlow(
            fn, body.code, checkNotNull(body.kind), body.type, cached, references = true,
        )
        val cfg = flow(true)
        val lazy = flow(false)
        check(cfg?.blocks == lazy?.blocks && cfg?.loops == lazy?.loops)
        if (cfg == null) return
        check(cfg.module === module && lazy?.module === module)
        fun add(bits: Int) { referenceFingerprint = referenceFingerprint * 1_000_003L + bits }
        fun value(v: SsaValue) {
            add(v.name)
            add(v.slot)
            // Includes nullability and the module-relative heap index. Avoid platform identity hashes.
            add(v.type.toString().hashCode())
        }
        var references = cfg.locals.any { it is RefType }
        for (block in cfg.blocks) {
            add(block.index)
            for (p in block.parameters) value(p)
            for (instruction in block.instructions) {
                add(instruction.effect.ordinal)
                add(instruction.op.ordinal)
                add(instruction.position.body)
                add(instruction.position.pc)
                instruction.inputs.forEach(::value)
                instruction.outputs.forEach(::value)
                instruction.recovery?.forEach(::value)
                if (instruction.op == SsaOp.Reference) {
                    check(instruction.reference != null && instruction.recovery != null)
                    references = true
                    managedRows++
                }
                if (instruction.op == SsaOp.Call && instruction.opcode == 0x14) {
                    check(instruction.inputs.last().type is RefType && instruction.recovery != null)
                    references = true
                    managedCalls++
                }
            }
            for (edge in block.successors) {
                add(edge.target)
                if (edge.target < 0) continue
                val target = cfg.blocks[edge.target]
                check(edge.arguments.size == target.parameters.size)
                for ((i, arg) in edge.arguments.withIndex()) {
                    check(module.isValueSubtype(arg.type, target.parameters[i].type))
                    value(arg)
                }
                check(edge.backedge == cfg.dominates(target.index, block.index))
            }
        }
        if (references) managed++
    }

    private fun checkProjection(fn: Int, body: Body, ir: ExecutableBody, missed: Boolean) {
        if (body.kind != ControlKind.Loop) return
        fun flow(cached: Boolean) = module.scalarFlow(
            fn, body.code, ControlKind.Loop, body.type, cached, terminalExits = true,
        )
        if (missed) {
            val cfg = flow(true)
            val lazy = flow(false)
            check(cfg?.blocks == lazy?.blocks && cfg?.loops == lazy?.loops)
            if (cfg != null) {
                terminalFlows++
                for (block in cfg.blocks) for (row in block.instructions) {
                    mix(row.position.body.toLong())
                    mix(row.position.pc.toLong())
                    mix(row.costBefore.toLong())
                }
            }
        }
        for (i in 0..3) {
            fun plan(cache: ExecutableBody?) = module.planRegisterBody(
                fn, body.code, ControlKind.Loop, cache, foldExtraction = true, loopType = body.type,
                accumulator = i and 1 != 0, superinstructions = i and 2 != 0, terminalExits = true,
            )
            val eager = plan(ir)
            val lazy = plan(null)
            check((eager == null) == (lazy == null))
            if (eager == null) continue
            checkNotNull(lazy)
            if (i == 0) terminalPlans++
            eager.verifyStackMaps(module, fn)
            lazy.verifyStackMaps(module, fn)
            check(eager.code.contentEquals(lazy.code) && eager.sites.size == lazy.sites.size)
            for (word in eager.code) mix(word.toLong())
            for (row in eager.sites.indices) {
                check(eager.sites[row] == lazy.sites[row] && eager.scopes[row].body === lazy.scopes[row].body)
                mix(eager.sites[row].bits)
            }
        }
    }

    private fun checkPlans(fn: Int, body: Body, ir: ExecutableBody) {
        checkReferences(fn, body)
        fun flow(cached: Boolean) = module.scalarFlow(fn, body.code, checkNotNull(body.kind), body.type, cached)
        val cfg = flow(true)
        val lazyFlow = flow(false)
        check(cfg?.blocks == lazyFlow?.blocks && cfg?.loops == lazyFlow?.loops)
        if (cfg != null) {
            blocks += cfg.blocks.size
            naturalLoops += cfg.loops.size
            for (block in cfg.blocks) {
                mix(block.immediateDominator.toLong())
                mix(block.cost.toLong())
                for (edge in block.successors) {
                    edges++
                    mix(edge.target.toLong())
                    edge.arguments.forEach { mix(it.name.toLong()) }
                    if (edge.target < 0) continue
                    val target = cfg.blocks[edge.target]
                    check(block.index in target.predecessors)
                    check(edge.arguments.map { it.type } == target.parameters.map { it.type })
                    check(edge.backedge == cfg.dominates(target.index, block.index))
                }
            }
        }
        // Include graphs rejected by the VM's profitability policy.
        fun graph(cache: ExecutableBody?) = module.lowerScalarBody(
            fn, body.code, checkNotNull(body.kind), cache, foldExtraction = true, loopType = body.type,
        )
        val common = graph(ir)
        val uncached = graph(null)
        if (common == null) checkProjection(fn, body, ir, cfg == null)
        check((common == null) == (uncached == null))
        if (common != null) {
            val value = common.ssaDigest()
            check(value == checkNotNull(uncached).ssaDigest()) { "inconsistent scalar IR in function $fn" }
            ssaFingerprint = ssaFingerprint * 1_000_003 + value
            graphs++
            rows += common.rows.size
            omitted += common.rows.count { it.omitted }
            joins += common.rows.count { it.entry != null }
        }
        if (common != null && common.domain.vectors && common.usesMemory) checkKernels(fn, body, ir)
        val variants = arrayOfNulls<RegisterPlan>(4)
        for (i in variants.indices) {
            fun select(cache: ExecutableBody?) = module.planRegisterBody(
                fn, body.code, checkNotNull(body.kind), cache, foldExtraction = true, loopType = body.type,
                accumulator = i and 1 != 0, superinstructions = i and 2 != 0,
            )
            val plan = select(ir)
            val lazy = select(null)
            variants[i] = plan
            check((plan == null) == (lazy == null) && (plan == null) == (variants[0] == null))
            if (plan == null) continue
            checkNotNull(lazy)
            checkNotNull(common)
            check(plan.peak == common.peak && plan.locals == common.locals && plan.recursive == common.recursive)
            check(plan.signature == common.root.signature && plan.usesMemory == common.usesMemory && plan.mixed == common.mixed)
            check(plan.vectors == common.domain.vectors && plan.vectors == lazy.vectors)
            check(plan.frameWords == lazy.frameWords && (!plan.vectors || plan.frameWords == plan.stride * 4))
            val baseline = checkNotNull(variants[0])
            check(plan.peak == baseline.peak && plan.frameCost == baseline.frameCost && plan.signature == baseline.signature)
            check(plan.locals == baseline.locals && plan.usesMemory == baseline.usesMemory)
            check(plan.mixed == baseline.mixed && plan.recursive == baseline.recursive && plan.directCall == baseline.directCall)
            check(plan.globalCount == baseline.globalCount && plan.globalCount == lazy.globalCount)
            for (slot in 0 until plan.globalCount) {
                check(plan.global(slot) == baseline.global(slot) && plan.global(slot) == lazy.global(slot))
            }
            if (i and 1 == 0) check(plan.accumulatorTransfers == 0)
            if (i and 2 == 0) check(plan.superinstructions == 0)
            val withoutAccumulator = checkNotNull(variants[i and 2])
            check(plan.code.size == withoutAccumulator.code.size && plan.superinstructions == withoutAccumulator.superinstructions)
            check(plan.sites.size == withoutAccumulator.sites.size)
            plan.verifyStackMaps(module, fn)
            lazy.verifyStackMaps(module, fn)
            check(plan.code.contentEquals(lazy.code) && plan.stride == lazy.stride && plan.sites.size == lazy.sites.size)
            check(plan.frameCost == lazy.frameCost && plan.peak == lazy.peak)
            mix(plan.stride.toLong())
            for (word in plan.code) mix(word.toLong())
            for (row in plan.sites.indices) {
                check(plan.sites[row] == lazy.sites[row] && plan.scopes[row].body === lazy.scopes[row].body)
                check(plan.sites[row] == withoutAccumulator.sites[row] &&
                    plan.scopes[row].body === withoutAccumulator.scopes[row].body)
                if (i == 2 && plan.code[row * RegisterOp.WIDTH] and 255 == RegisterOp.LOAD_TREE) loadTrees++
                mix(plan.sites[row].bits)
                mix((plan.scopes[row].body as FrozenInstructions).id.ordinal.toLong())
            }
            words[i] += plan.code.size
            fused[i] += plan.superinstructions
            transfers[i] += plan.accumulatorTransfers
            if (i == 0) {
                plans++
                if (plan.mixed) mixed++
                if (plan.directCall) direct++
                if (plan.globalCount != 0) {
                    globalPlans++
                    if ((0 until plan.globalCount).any { plan.global(it).written }) globalWriters++
                }
            }
        }
    }
}

/** Stable across hosts, independent of register scheduling and encoding. */
private fun ScalarGraph.ssaDigest(): Long {
    var hash = 0L
    fun add(value: Int) { hash = hash * 1_000_003 + value }
    fun label(target: ScalarLabel) {
        if (target !== outer) check(rows[target.address].entry != null)
        add(target.address)
        add(target.base)
        add(target.arity)
    }
    add((root.body as FrozenInstructions).id.ordinal)
    add(locals)
    add(peak)
    add(instructions)
    add(domain.ordinal)
    add(rows.size)
    add(constants.size)
    for (constant in constants) {
        add(constant.destination)
        add(constant.left)
        add(constant.right)
    }
    var offset = 0
    for ((index, row) in rows.withIndex()) {
        // Positive SSA names are one-based definitions preceding this use.
        check(row.leftName <= index && row.rightName <= index && row.thirdName <= index)
        check(row.height in 0..peak && row.pc in 0..row.scope.body.size)
        check(row.offset == offset && row.cost >= 0)
        offset = if (row.opcode == ScalarOp.CALL) 0 else row.after
        add((row.scope.body as FrozenInstructions).id.ordinal)
        add(row.pc)
        add(row.height)
        add(row.cost)
        add(row.operation)
        add(row.destination)
        add(row.left)
        add(row.right)
        add(row.leftName)
        add(row.rightName)
        if (row.opcode == ScalarOp.SIMD || row.opcode == ScalarOp.SIMD_MEMORY) {
            add(row.thirdName)
            add(row.third)
            add(row.simd.opcode)
            fun literal(word: Long) {
                add(word.toInt())
                add((word ushr 32).toInt())
            }
            when (val ins = row.simd) {
                is Instr.Simd.Constant -> { literal(ins.low); literal(ins.high) }
                is Instr.Simd.Shuffle -> { literal(ins.low); literal(ins.high) }
                is Instr.Simd.Lane -> add(ins.lane)
                is Instr.Simd.Memory -> {
                    add(ins.memoryIndex)
                    add(ins.align)
                    literal(ins.offset.toLong())
                    add(ins.lane)
                }
                is Instr.Simd.Plain -> Unit
            }
        }
        add(row.lastReads)
        add(if (row.omitted) 1 else 0)
        add(row.entry?.lastBackedge ?: -2)
        row.target?.let { label(it) }
        add(row.recovery?.size ?: -1)
        row.recovery?.forEach { add(it.toInt()) }
    }
    for (table in tables) {
        add(table.size)
        for (target in table) label(target)
    }
    return hash
}
