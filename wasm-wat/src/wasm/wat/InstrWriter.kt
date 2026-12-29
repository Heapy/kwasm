@file:OptIn(io.heapy.kwasm.InternalKwasmApi::class, io.heapy.kwasm.ExperimentalKwasmApi::class)

package io.heapy.kwasm.wat

import io.heapy.kwasm.binary.AtomicOperator
import io.heapy.kwasm.binary.Instr.WideArithmetic
import io.heapy.kwasm.binary.SimdImmediate
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.wat.Sexpr.*

/** Folded and unfolded instructions share the same immediate parser and binary encoding. */
internal class InstrWriter(
    private val out: BinaryWriter,
    private val composer: ModuleWriter,
) {
    private class Label(val name: String?, var acceptsElse: Boolean)

    private val labels = ArrayDeque<Label>()
    private val locals = IndexSpace("local")

    fun setLocals(bindings: List<Pair<String?, WatType>>) {
        for ((name, _) in bindings) locals.define(name)
    }

    fun writeSeq(items: List<Sexpr>) = writeSequence(items)

    // Folded expressions and control arms can be nested independently of the host stack.
    private val writeSequence = DeepRecursiveFunction<List<Sexpr>, Unit> { items ->
        val depth = labels.size
        var pos = 0
        while (pos < items.size) {
            when (val item = items[pos++]) {
                is Node -> writeFolded(item)
                is Str -> throw WatException("unexpected string at ${item.pos}")
                is Sym -> when (val mnemonic = item.text) {
                    "block", "loop", "if", "try_table" -> {
                        val label = items.getOrNull(pos).identifier
                        if (label != null) pos++
                        val begin = pos
                        while (items.getOrNull(pos).isTypeUse()) pos++
                        val type = items.subList(begin, pos)
                        val catchStart = pos
                        if (mnemonic == "try_table") while (items.getOrNull(pos).isCatch()) pos++
                        beginBlock(mnemonic, label, type, items.subList(catchStart, pos))
                    }
                    "else", "end" -> {
                        if (labels.size <= depth) throw WatException("unexpected $mnemonic")
                        val label = items.getOrNull(pos).identifier
                        if (label != null) {
                            if (labels.last().name != label) throw WatException("mismatched $mnemonic label $label")
                            pos++
                        }
                        if (mnemonic == "else") {
                            if (!labels.last().acceptsElse) throw WatException("unexpected else")
                            labels.last().acceptsElse = false
                            out.writeByte(0x05)
                        } else endBlock()
                    }
                    else -> {
                        val match = instruction(mnemonic)
                        val end = immediateEnd(match, items, pos)
                        writeMatched(match, items.subList(pos, end))
                        pos = end
                    }
                }
            }
        }
        if (labels.size != depth) throw WatException("unclosed control instruction")
    }

    private fun instruction(text: String): Match =
        matchMnemonic(text) ?: throw WatException("unknown instruction '$text'")

    private fun Sexpr?.isIndex(): Boolean =
        identifier != null || symbol?.firstOrNull() in '0'..'9'

    private fun immediateEnd(match: Match, items: List<Sexpr>, start: Int): Int {
        var pos = start
        fun next(): Sexpr? = items.getOrNull(pos)
        fun optionalIndex() {
            if (next().isIndex()) pos++
        }
        fun requiredIndex() {
            if (!next().isIndex()) throw WatException("expected index for ${match.text}")
            pos++
        }
        fun requiredReference() {
            if (next() !is Sym && next().head != "ref") throw WatException("expected reference type for ${match.text}")
            pos++
        }
        when (match.kind) {
            MatchKind.PLAIN, MatchKind.PLAIN_FC, MatchKind.REF_IS_NULL, MatchKind.GC -> Unit
            MatchKind.STRUCT_FIELD, MatchKind.ARRAY_FIXED, MatchKind.ARRAY_COPY,
            MatchKind.ARRAY_DATA, MatchKind.ARRAY_ELEM -> {
                requiredIndex()
                requiredIndex()
            }
            MatchKind.CONT_BIND, MatchKind.SWITCH -> {
                requiredIndex()
                requiredIndex()
            }
            MatchKind.RESUME -> {
                requiredIndex()
                if (match.opcode == 0xe4) requiredIndex()
                while (next().head == "on") pos++
            }
            MatchKind.REF_CAST -> requiredReference()
            MatchKind.BR_CAST -> {
                requiredIndex()
                requiredReference()
                requiredReference()
            }
            MatchKind.I32_CONST, MatchKind.I64_CONST, MatchKind.F32_CONST, MatchKind.F64_CONST, MatchKind.REF_NULL -> {
                if (next() !is Sym && !(match.kind == MatchKind.REF_NULL && next().head == "exact")) {
                    throw WatException("expected immediate for ${match.text}")
                }
                pos++
            }
            MatchKind.BR_TABLE -> {
                requiredIndex()
                while (next().isIndex()) pos++
            }
            MatchKind.CALL_INDIRECT, MatchKind.RETURN_CALL_INDIRECT -> {
                optionalIndex()
                while (next().isTypeUse()) pos++
            }
            MatchKind.SELECT -> while (next().head == "result") pos++
            MatchKind.MEMORY_SIZE, MatchKind.MEMORY_GROW, MatchKind.MEMORY_FILL,
            MatchKind.TABLE_GET, MatchKind.TABLE_SET, MatchKind.TABLE_SIZE,
            MatchKind.TABLE_GROW, MatchKind.TABLE_FILL -> optionalIndex()
            MatchKind.MEMORY_INIT, MatchKind.TABLE_INIT -> {
                requiredIndex()
                optionalIndex()
            }
            MatchKind.TABLE_COPY, MatchKind.MEMORY_COPY -> if (next().isIndex()) {
                pos++
                requiredIndex()
            }
            MatchKind.SIMD -> when (checkNotNull(SimdOperator.fromCode(match.opcode)).immediate) {
                SimdImmediate.CONSTANT -> {
                    val width = vectorWidth(next().expectSymbol())
                    pos++
                    repeat(128 / width) {
                        if (next() !is Sym) throw WatException("missing lane for v128.const")
                        pos++
                    }
                }
                SimdImmediate.SHUFFLE -> repeat(16) { requiredIndex() }
                SimdImmediate.LANE -> requiredIndex()
                SimdImmediate.MEMORY, SimdImmediate.MEMORY_LANE -> {
                    val lane = match.opcode in 0x54..0x5b
                    // A single index on a lane access is the lane, not the memory.
                    val second = items.getOrNull(pos + 1)
                    if (next().head == "type") pos++
                    else if (!lane || second.isIndex() || second.symbol?.startsWith("offset=") == true ||
                        second.symbol?.startsWith("align=") == true
                    ) optionalIndex()
                    if (next().symbol?.startsWith("offset=") == true) pos++
                    if (next().symbol?.startsWith("align=") == true) pos++
                    if (lane) requiredIndex()
                }
                SimdImmediate.NONE -> Unit
            }
            MatchKind.LOAD_STORE, MatchKind.ATOMIC -> {
                val atomic = if (match.kind == MatchKind.ATOMIC) AtomicOperator.fromCode(match.opcode) else null
                if (atomic?.hasMemory != false) {
                    if (next().head == "type" && match.opcode <= 0xff) pos++ else optionalIndex()
                }
                if (atomic?.acceptsOrder == true && (next().symbol == "acqrel" || next().symbol == "seqcst")) pos++
                if (atomic?.hasMemory == false) return pos
                if (next().symbol?.startsWith("offset=") == true) pos++
                if (next().symbol?.startsWith("align=") == true) pos++
            }
            else -> requiredIndex()
        }
        return pos
    }

    private suspend fun DeepRecursiveScope<List<Sexpr>, Unit>.writeFolded(node: Node) {
        val items = node.items
        val mnemonic = items.firstOrNull().expectSymbol()
        if (mnemonic == "block" || mnemonic == "loop" || mnemonic == "if" || mnemonic == "try_table") {
            val label = items.getOrNull(1).identifier
            val start = if (label != null) 2 else 1
            var pos = start
            while (items.getOrNull(pos).isTypeUse()) pos++
            val type = items.subList(start, pos)
            if (mnemonic == "if") {
                val condition = pos
                while (pos < items.size && items[pos].head != "then") {
                    if (items[pos] !is Node) throw WatException("expected folded if condition")
                    pos++
                }
                callRecursive(items.subList(condition, pos))
                beginBlock(mnemonic, label, type)
                val thenArm = items.getOrNull(pos++) as? Node ?: throw WatException("missing then arm")
                callRecursive(thenArm.items.drop(1))
                if (items.getOrNull(pos).head == "else") {
                    out.writeByte(0x05)
                    callRecursive((items[pos++] as Node).items.drop(1))
                }
                if (pos != items.size) throw WatException("unexpected field after then/else")
            } else {
                val catchStart = pos
                if (mnemonic == "try_table") while (items.getOrNull(pos).isCatch()) pos++
                beginBlock(mnemonic, label, type, items.subList(catchStart, pos))
                callRecursive(items.subList(pos, items.size))
            }
            endBlock()
            return
        }

        val match = instruction(mnemonic)
        val end = immediateEnd(match, items, 1)
        // Operand evaluation is left to right, before the enclosing instruction.
        for (i in end until items.size) {
            if (items[i] !is Node) throw WatException("expected folded operand for $mnemonic")
        }
        if (end < items.size) callRecursive(items.subList(end, items.size))
        writeMatched(match, items.subList(1, end))
    }

    private fun Sexpr?.isCatch(): Boolean = when (head) {
        "catch", "catch_ref", "catch_all", "catch_all_ref" -> true
        else -> false
    }

    private fun beginBlock(
        kind: String,
        label: String?,
        type: List<Sexpr>,
        catches: List<Sexpr> = emptyList(),
    ) {
        out.writeByte(when (kind) {
            "block" -> 0x02
            "loop" -> 0x03
            "try_table" -> 0x1f
            else -> 0x04
        })
        val result = (type.singleOrNull() as? Node)?.takeIf { it.head == "result" }
        when {
            type.isEmpty() || result?.items?.size == 1 -> out.writeByte(0x40)
            result?.items?.size == 2 -> out.writeValType(composer.valType(result.items[1]))
            else -> out.writeS64(composer.typeUse(type, allowNames = false).toUInt().toLong())
        }
        if (kind == "try_table") {
            out.writeU32Int(catches.size)
            // Catch destinations are labels outside the new try body.
            for (clause in catches) {
                val parts = (clause as Node).items
                val code = when (clause.head) {
                    "catch" -> 0
                    "catch_ref" -> 1
                    "catch_all" -> 2
                    else -> 3
                }
                val expected = if (code < 2) 3 else 2
                if (parts.size != expected) throw WatException("invalid catch at ${clause.pos}")
                out.writeByte(code)
                if (code < 2) out.writeU32Int(composer.tags.resolve(parts[1]))
                out.writeU32Int(resolveLabel(parts.last()))
            }
        }
        labels.addLast(Label(label, kind == "if"))
    }

    private fun endBlock() {
        labels.removeLast()
        out.writeByte(0x0b)
    }

    private fun resolveLabel(item: Sexpr): Int {
        val name = item.identifier ?: return parseIndex(item.expectSymbol())
        for (i in labels.indices.reversed()) {
            if (labels[i].name == name) return labels.lastIndex - i
        }
        throw WatException("unknown label $name")
    }

    private fun prefixed(subopcode: Int) {
        out.writeByte(0xfc).writeU32Int(subopcode)
    }

    private fun writeMatched(m: Match, args: List<Sexpr>) {
        fun index(space: IndexSpace): Int = args.firstOrNull()?.let(space::resolve) ?: 0
        when (m.kind) {
            MatchKind.PLAIN, MatchKind.REF_IS_NULL -> out.writeByte(m.opcode)
            MatchKind.PLAIN_FC -> prefixed(m.opcode)
            MatchKind.ATOMIC -> {
                val op = checkNotNull(AtomicOperator.fromCode(m.opcode))
                out.writeByte(0xfe).writeU32Int(op.subOpcode)
                if (op.hasMemory) writeMemArg(op.alignment, args, op)
                else if (op.acceptsOrder) out.writeByte(if (args.firstOrNull().symbol == "acqrel") 1 else 0)
            }
            MatchKind.SIMD -> writeSimd(checkNotNull(SimdOperator.fromCode(m.opcode)), args)
            MatchKind.GC -> out.writeByte(0xfb).writeU32Int(m.opcode)
            MatchKind.GC_TYPE -> out.writeByte(0xfb).writeU32Int(m.opcode).writeU32Int(index(composer.typeIndices))
            MatchKind.STRUCT_FIELD, MatchKind.ARRAY_FIXED, MatchKind.ARRAY_COPY,
            MatchKind.ARRAY_DATA, MatchKind.ARRAY_ELEM -> {
                val type = index(composer.typeIndices)
                val second = when (m.kind) {
                    MatchKind.STRUCT_FIELD -> composer.structFields[type]?.resolve(args[1])
                        ?: parseIndex(args[1].expectSymbol())
                    MatchKind.ARRAY_FIXED -> parseIndex(args[1].expectSymbol())
                    MatchKind.ARRAY_COPY -> composer.typeIndices.resolve(args[1])
                    MatchKind.ARRAY_DATA -> {
                        composer.needsDataCount = true
                        composer.data.resolve(args[1])
                    }
                    MatchKind.ARRAY_ELEM -> composer.elements.resolve(args[1])
                }
                out.writeByte(0xfb).writeU32Int(m.opcode).writeU32Int(type).writeU32Int(second)
            }
            MatchKind.REF_CAST -> {
                val target = composer.referenceType(args.single())
                val subopcode = if (target.nullable) m.opcode + 1 else m.opcode
                out.writeByte(0xfb).writeU32Int(subopcode).writeHeapType(target)
            }
            MatchKind.BR_CAST -> {
                val source = composer.referenceType(args[1])
                val target = composer.referenceType(args[2])
                val flags = (if (source.nullable) 1 else 0) or (if (target.nullable) 2 else 0)
                out.writeByte(0xfb).writeU32Int(m.opcode).writeByte(flags).writeU32Int(resolveLabel(args.first()))
                out.writeHeapType(source)
                out.writeHeapType(target)
            }
            MatchKind.I32_CONST -> out.writeByte(0x41).writeS32(integerBits(args[0].expectSymbol(), 32).toInt())
            MatchKind.I64_CONST -> out.writeByte(0x42).writeS64(integerBits(args[0].expectSymbol(), 64))
            MatchKind.F32_CONST -> out.writeByte(0x43).writeU32Le(floatBits(args[0].expectSymbol(), 32).toInt())
            MatchKind.F64_CONST -> out.writeByte(0x44).writeF64(Double.fromBits(floatBits(args[0].expectSymbol(), 64)))
            MatchKind.LOCAL_GET, MatchKind.LOCAL_SET, MatchKind.LOCAL_TEE ->
                out.writeByte(m.opcode).writeU32Int(index(locals))
            MatchKind.GLOBAL_GET, MatchKind.GLOBAL_SET ->
                out.writeByte(m.opcode).writeU32Int(index(composer.globals))
            MatchKind.CALL, MatchKind.RETURN_CALL, MatchKind.REF_FUNC ->
                out.writeByte(m.opcode).writeU32Int(index(composer.functions))
            MatchKind.THROW -> out.writeByte(m.opcode).writeU32Int(index(composer.tags))
            MatchKind.CALL_REF -> out.writeByte(m.opcode).writeU32Int(index(composer.typeIndices))
            MatchKind.CONT_BIND, MatchKind.SWITCH -> {
                val second = if (m.kind == MatchKind.SWITCH) composer.tags else composer.typeIndices
                out.writeByte(m.opcode).writeU32Int(index(composer.typeIndices)).writeU32Int(second.resolve(args[1]))
            }
            MatchKind.RESUME -> {
                out.writeByte(m.opcode).writeU32Int(index(composer.typeIndices))
                val start = if (m.opcode == 0xe4) {
                    out.writeU32Int(composer.tags.resolve(args[1]))
                    2
                } else 1
                out.writeU32Int(args.size - start)
                for (i in start until args.size) {
                    val clause = args[i].expectNode().items
                    if (clause.size != 3) throw WatException("expected tag and handler in on clause")
                    val switch = clause[2].symbol == "switch"
                    out.writeByte(if (switch) 1 else 0).writeU32Int(composer.tags.resolve(clause[1]))
                    if (!switch) out.writeU32Int(resolveLabel(clause[2]))
                }
            }
            MatchKind.BR, MatchKind.BR_IF ->
                out.writeByte(m.opcode).writeU32Int(resolveLabel(args.first()))
            MatchKind.BR_TABLE -> {
                out.writeByte(0x0e).writeU32Int(args.size - 1)
                for (arg in args) out.writeU32Int(resolveLabel(arg))
            }
            MatchKind.CALL_INDIRECT, MatchKind.RETURN_CALL_INDIRECT -> {
                val explicitTable = args.firstOrNull() is Sym
                val type = composer.typeUse(if (explicitTable) args.drop(1) else args, allowNames = false)
                out.writeByte(m.opcode).writeU32Int(type).writeU32Int(if (explicitTable) index(composer.tables) else 0)
            }
            MatchKind.SELECT -> if (args.isEmpty()) {
                out.writeByte(0x1b)
            } else {
                val types = args.flatMap { (it as Node).items.drop(1) }
                out.writeByte(0x1c).writeU32Int(types.size)
                for (type in types) out.writeValType(composer.valType(type))
            }
            MatchKind.REF_NULL -> {
                val heap = args.first()
                out.writeByte(0xd0).writeHeapType(WatType(0x63, composer.heapType(heap), heap.head == "exact"))
            }
            MatchKind.MEMORY_SIZE, MatchKind.MEMORY_GROW ->
                out.writeByte(m.opcode).writeU32Int(index(composer.memories))
            MatchKind.TABLE_GET, MatchKind.TABLE_SET ->
                out.writeByte(m.opcode).writeU32Int(index(composer.tables))
            MatchKind.MEMORY_COPY, MatchKind.TABLE_COPY -> {
                val space = if (m.kind == MatchKind.MEMORY_COPY) composer.memories else composer.tables
                prefixed(m.opcode)
                out.writeU32Int(index(space))
                out.writeU32Int(args.getOrNull(1)?.let(space::resolve) ?: 0)
            }
            MatchKind.TABLE_SIZE, MatchKind.TABLE_GROW, MatchKind.TABLE_FILL, MatchKind.MEMORY_FILL -> {
                prefixed(m.opcode)
                out.writeU32Int(index(if (m.kind == MatchKind.MEMORY_FILL) composer.memories else composer.tables))
            }
            MatchKind.MEMORY_INIT, MatchKind.TABLE_INIT -> {
                val memory = m.kind == MatchKind.MEMORY_INIT
                if (memory) composer.needsDataCount = true
                val target = if (memory) composer.memories else composer.tables
                val segments = if (memory) composer.data else composer.elements
                prefixed(m.opcode)
                // Text puts the optional destination first. The binary starts with the segment.
                out.writeU32Int(segments.resolve(args.last()))
                out.writeU32Int(if (args.size == 2) index(target) else 0)
            }
            MatchKind.DATA_DROP, MatchKind.ELEM_DROP -> {
                val memory = m.kind == MatchKind.DATA_DROP
                if (memory) composer.needsDataCount = true
                prefixed(m.opcode)
                out.writeU32Int(index(if (memory) composer.data else composer.elements))
            }
            MatchKind.LOAD_STORE -> writeMemoryAccess(m.opcode, args)
        }
    }

    private fun writeSimd(op: SimdOperator, args: List<Sexpr>) {
        fun lane(arg: Sexpr) {
            val index = parseNat(arg.expectSymbol())
            if (index > 255uL) throw WatException("lane index out of byte range")
            out.writeByte(index.toInt())
        }
        out.writeByte(0xfd).writeU32Int(op.subOpcode)
        when (op.immediate) {
            SimdImmediate.NONE -> Unit
            SimdImmediate.CONSTANT -> out.writeVector(args, 0)
            SimdImmediate.SHUFFLE, SimdImmediate.LANE -> args.forEach { lane(it) }
            SimdImmediate.MEMORY -> writeMemArg(op.alignment, args)
            SimdImmediate.MEMORY_LANE -> {
                writeMemArg(op.alignment, args.subList(0, args.lastIndex))
                lane(args.last())
            }
        }
    }

    private fun writeMemoryAccess(opcode: Int, args: List<Sexpr>) {
        val natural = when (opcode) {
            0x29, 0x2b, 0x37, 0x39 -> 3
            0x28, 0x2a, 0x34, 0x35, 0x36, 0x38, 0x3e -> 2
            0x2e, 0x2f, 0x32, 0x33, 0x3b, 0x3d, 0x30fc, 0x31fc -> 1
            else -> 0
        }
        out.writeByte(opcode)
        if (opcode > 0xff) out.writeU32Int(opcode ushr 8)
        writeMemArg(natural, args)
    }

    private fun writeMemArg(natural: Int, args: List<Sexpr>, atomic: AtomicOperator? = null) {
        var ordering: Int? = null
        var memory = 0
        var array: Int? = null
        var offset = 0uL
        var alignment = natural
        for (arg in args) {
            if (arg.head == "type") {
                array = composer.typeIndices.resolve(arg.expectNode().argument())
                continue
            }
            val text = arg.expectSymbol()
            when {
                text == "acqrel" -> ordering = checkNotNull(atomic).acquireReleaseByte
                text == "seqcst" -> ordering = 0
                text.startsWith("offset=") -> offset = parseNat(text.substringAfter('='))
                text.startsWith("align=") -> {
                    val bytes = parseNat(text.substringAfter('='))
                    if (bytes > UInt.MAX_VALUE.toULong() || bytes.countOneBits() != 1) throw WatException("alignment must be a power of two")
                    alignment = bytes.countTrailingZeroBits()
                }
                else -> memory = composer.memories.resolve(arg)
            }
        }
        if (array != null && offset > UInt.MAX_VALUE.toULong()) throw WatException("array offset out of range")
        if ((ordering != null || array != null) && alignment >= 16) throw WatException("alignment out of range")
        val target = when {
            array != null -> 0x20
            memory != 0 -> 0x40
            else -> 0
        }
        out.writeU32Int(alignment or target or (if (ordering != null) 0x10 else 0))
        if (target != 0) out.writeU32Int(array ?: memory)
        if (ordering != null) out.writeByte(ordering)
        out.writeU64(offset)
    }
}

/** Instruction match descriptor produced by [matchMnemonic]. */
internal data class Match(val text: String, val kind: MatchKind, val opcode: Int = 0)
internal enum class MatchKind {
    PLAIN, PLAIN_FC, SIMD, SELECT, I32_CONST, I64_CONST, F32_CONST, F64_CONST,
    LOCAL_GET, LOCAL_SET, LOCAL_TEE, GLOBAL_GET, GLOBAL_SET,
    BR, BR_IF, BR_TABLE, CALL, CALL_INDIRECT, RETURN_CALL, RETURN_CALL_INDIRECT,
    REF_NULL, REF_FUNC, REF_IS_NULL, CALL_REF, THROW, CONT_BIND, RESUME, SWITCH,
    GC, GC_TYPE, STRUCT_FIELD, ARRAY_FIXED, ARRAY_COPY, ARRAY_DATA, ARRAY_ELEM, REF_CAST, BR_CAST,
    MEMORY_SIZE, MEMORY_GROW, MEMORY_COPY, MEMORY_FILL, MEMORY_INIT, DATA_DROP,
    TABLE_GET, TABLE_SET, TABLE_SIZE, TABLE_GROW, TABLE_FILL, TABLE_COPY, TABLE_INIT, ELEM_DROP,
    LOAD_STORE, ATOMIC,
}


private fun buildMnemonicTable(): Map<String, Match> {
    val t = mutableMapOf<String, Match>()
    for (op in AtomicOperator.entries) t[op.mnemonic] = Match(op.mnemonic, MatchKind.ATOMIC, op.subOpcode)
    for (op in SimdOperator.entries) t[op.mnemonic] = Match(op.mnemonic, MatchKind.SIMD, op.subOpcode)
    fun plain(name: String, op: Int) { t[name] = Match(name, MatchKind.PLAIN, op) }
    // control
    plain("unreachable", 0x00); plain("nop", 0x01)
    plain("return", 0x0F)
    t["throw"] = Match("throw", MatchKind.THROW, 0x08)
    plain("throw_ref", 0x0a)
    t["cont.new"] = Match("cont.new", MatchKind.CALL_REF, 0xe0)
    t["cont.bind"] = Match("cont.bind", MatchKind.CONT_BIND, 0xe1)
    t["suspend"] = Match("suspend", MatchKind.THROW, 0xe2)
    t["resume"] = Match("resume", MatchKind.RESUME, 0xe3)
    t["resume_throw"] = Match("resume_throw", MatchKind.RESUME, 0xe4)
    t["resume_throw_ref"] = Match("resume_throw_ref", MatchKind.RESUME, 0xe5)
    t["switch"] = Match("switch", MatchKind.SWITCH, 0xe6)
    plain("i32.clz", 0x67); plain("i32.ctz", 0x68); plain("i32.popcnt", 0x69)
    plain("i64.clz", 0x79); plain("i64.ctz", 0x7A); plain("i64.popcnt", 0x7B)
    // comparisons / arithmetic - i32
    val i32 = listOf(
        "eqz" to 0x45, "eq" to 0x46, "ne" to 0x47, "lt_s" to 0x48, "lt_u" to 0x49,
        "gt_s" to 0x4A, "gt_u" to 0x4B, "le_s" to 0x4C, "le_u" to 0x4D, "ge_s" to 0x4E, "ge_u" to 0x4F,
        "add" to 0x6A, "sub" to 0x6B, "mul" to 0x6C, "div_s" to 0x6D, "div_u" to 0x6E,
        "rem_s" to 0x6F, "rem_u" to 0x70, "and" to 0x71, "or" to 0x72, "xor" to 0x73,
        "shl" to 0x74, "shr_s" to 0x75, "shr_u" to 0x76, "rotl" to 0x77, "rotr" to 0x78,
    )
    for ((suf, op) in i32) plain("i32.$suf", op)
    val i64 = listOf(
        "eqz" to 0x50, "eq" to 0x51, "ne" to 0x52, "lt_s" to 0x53, "lt_u" to 0x54,
        "gt_s" to 0x55, "gt_u" to 0x56, "le_s" to 0x57, "le_u" to 0x58, "ge_s" to 0x59, "ge_u" to 0x5A,
        "add" to 0x7C, "sub" to 0x7D, "mul" to 0x7E, "div_s" to 0x7F, "div_u" to 0x80,
        "rem_s" to 0x81, "rem_u" to 0x82, "and" to 0x83, "or" to 0x84, "xor" to 0x85,
        "shl" to 0x86, "shr_s" to 0x87, "shr_u" to 0x88, "rotl" to 0x89, "rotr" to 0x8A,
    )
    for ((suf, op) in i64) plain("i64.$suf", op)
    val f32 = listOf(
        "eq" to 0x5B, "ne" to 0x5C, "lt" to 0x5D, "gt" to 0x5E, "le" to 0x5F, "ge" to 0x60,
        "abs" to 0x8B, "neg" to 0x8C, "ceil" to 0x8D, "floor" to 0x8E, "trunc" to 0x8F,
        "nearest" to 0x90, "sqrt" to 0x91, "add" to 0x92, "sub" to 0x93, "mul" to 0x94,
        "div" to 0x95, "min" to 0x96, "max" to 0x97, "copysign" to 0x98,
    )
    for ((suf, op) in f32) plain("f32.$suf", op)
    val f64 = listOf(
        "eq" to 0x61, "ne" to 0x62, "lt" to 0x63, "gt" to 0x64, "le" to 0x65, "ge" to 0x66,
        "abs" to 0x99, "neg" to 0x9A, "ceil" to 0x9B, "floor" to 0x9C, "trunc" to 0x9D,
        "nearest" to 0x9E, "sqrt" to 0x9F, "add" to 0xA0, "sub" to 0xA1, "mul" to 0xA2,
        "div" to 0xA3, "min" to 0xA4, "max" to 0xA5, "copysign" to 0xA6,
    )
    for ((suf, op) in f64) plain("f64.$suf", op)
    // conversions
    plain("i32.wrap_i64", 0xA7)
    plain("i32.trunc_f32_s", 0xA8); plain("i32.trunc_f32_u", 0xA9)
    plain("i32.trunc_f64_s", 0xAA); plain("i32.trunc_f64_u", 0xAB)
    plain("i64.extend_i32_s", 0xAC); plain("i64.extend_i32_u", 0xAD)
    plain("i64.trunc_f32_s", 0xAE); plain("i64.trunc_f32_u", 0xAF)
    plain("i64.trunc_f64_s", 0xB0); plain("i64.trunc_f64_u", 0xB1)
    plain("f32.convert_i32_s", 0xB2); plain("f32.convert_i32_u", 0xB3)
    plain("f32.convert_i64_s", 0xB4); plain("f32.convert_i64_u", 0xB5)
    plain("f32.demote_f64", 0xB6)
    plain("f64.convert_i32_s", 0xB7); plain("f64.convert_i32_u", 0xB8)
    plain("f64.convert_i64_s", 0xB9); plain("f64.convert_i64_u", 0xBA)
    plain("f64.promote_f32", 0xBB)
    plain("i32.reinterpret_f32", 0xBC); plain("i64.reinterpret_f64", 0xBD)
    plain("f32.reinterpret_i32", 0xBE); plain("f64.reinterpret_i64", 0xBF)
    // sign-extension
    plain("i32.extend8_s", 0xC0); plain("i32.extend16_s", 0xC1)
    plain("i64.extend8_s", 0xC2); plain("i64.extend16_s", 0xC3); plain("i64.extend32_s", 0xC4)
    // drop
    plain("drop", 0x1A)
    // constants
    t["i32.const"] = Match("i32.const", MatchKind.I32_CONST)
    t["i64.const"] = Match("i64.const", MatchKind.I64_CONST)
    t["f32.const"] = Match("f32.const", MatchKind.F32_CONST)
    t["f64.const"] = Match("f64.const", MatchKind.F64_CONST)
    // variable
    t["local.get"] = Match("local.get", MatchKind.LOCAL_GET, 0x20)
    t["local.set"] = Match("local.set", MatchKind.LOCAL_SET, 0x21)
    t["local.tee"] = Match("local.tee", MatchKind.LOCAL_TEE, 0x22)
    t["global.get"] = Match("global.get", MatchKind.GLOBAL_GET, 0x23)
    t["global.set"] = Match("global.set", MatchKind.GLOBAL_SET, 0x24)
    // control
    t["br"] = Match("br", MatchKind.BR, 0x0C)
    t["br_if"] = Match("br_if", MatchKind.BR_IF, 0x0D)
    t["br_table"] = Match("br_table", MatchKind.BR_TABLE, 0x0E)
    t["call"] = Match("call", MatchKind.CALL, 0x10)
    t["call_indirect"] = Match("call_indirect", MatchKind.CALL_INDIRECT, 0x11)
    t["return_call"] = Match("return_call", MatchKind.RETURN_CALL, 0x12)
    t["return_call_indirect"] = Match("return_call_indirect", MatchKind.RETURN_CALL_INDIRECT, 0x13)
    // references
    t["ref.null"] = Match("ref.null", MatchKind.REF_NULL, 0xD0)
    t["ref.func"] = Match("ref.func", MatchKind.REF_FUNC, 0xD2)
    t["ref.is_null"] = Match("ref.is_null", MatchKind.REF_IS_NULL, 0xD1)
    t["call_ref"] = Match("call_ref", MatchKind.CALL_REF, 0x14)
    t["return_call_ref"] = Match("return_call_ref", MatchKind.CALL_REF, 0x15)
    fun gc(name: String, opcode: Int, kind: MatchKind = MatchKind.GC) {
        t[name] = Match(name, kind, opcode)
    }
    gc("struct.new", 0, MatchKind.GC_TYPE)
    gc("struct.new_default", 1, MatchKind.GC_TYPE)
    gc("struct.get", 2, MatchKind.STRUCT_FIELD)
    gc("struct.get_s", 3, MatchKind.STRUCT_FIELD)
    gc("struct.get_u", 4, MatchKind.STRUCT_FIELD)
    gc("struct.set", 5, MatchKind.STRUCT_FIELD)
    gc("array.new", 6, MatchKind.GC_TYPE)
    gc("array.new_default", 7, MatchKind.GC_TYPE)
    gc("array.new_fixed", 8, MatchKind.ARRAY_FIXED)
    gc("array.new_data", 9, MatchKind.ARRAY_DATA)
    gc("array.new_elem", 10, MatchKind.ARRAY_ELEM)
    gc("array.get", 11, MatchKind.GC_TYPE)
    gc("array.get_s", 12, MatchKind.GC_TYPE)
    gc("array.get_u", 13, MatchKind.GC_TYPE)
    gc("array.set", 14, MatchKind.GC_TYPE)
    gc("array.len", 15)
    gc("array.fill", 16, MatchKind.GC_TYPE)
    gc("array.copy", 17, MatchKind.ARRAY_COPY)
    gc("array.init_data", 18, MatchKind.ARRAY_DATA)
    gc("array.init_elem", 19, MatchKind.ARRAY_ELEM)
    gc("ref.test", 20, MatchKind.REF_CAST)
    gc("ref.cast", 22, MatchKind.REF_CAST)
    gc("br_on_cast", 24, MatchKind.BR_CAST)
    gc("br_on_cast_fail", 25, MatchKind.BR_CAST)
    gc("any.convert_extern", 26)
    gc("extern.convert_any", 27)
    gc("ref.i31", 28)
    gc("i31.get_s", 29)
    gc("i31.get_u", 30)
    gc("struct.new_desc", 32, MatchKind.GC_TYPE)
    gc("struct.new_default_desc", 33, MatchKind.GC_TYPE)
    gc("ref.get_desc", 34, MatchKind.GC_TYPE)
    gc("ref.cast_desc_eq", 35, MatchKind.REF_CAST)
    gc("br_on_cast_desc_eq", 37, MatchKind.BR_CAST)
    gc("br_on_cast_desc_eq_fail", 38, MatchKind.BR_CAST)
    plain("ref.eq", 0xd3)
    plain("ref.as_non_null", 0xd4)
    t["br_on_null"] = Match("br_on_null", MatchKind.BR_IF, 0xd5)
    t["br_on_non_null"] = Match("br_on_non_null", MatchKind.BR_IF, 0xd6)
    // memory bulk
    t["memory.size"] = Match("memory.size", MatchKind.MEMORY_SIZE, 0x3f)
    t["memory.grow"] = Match("memory.grow", MatchKind.MEMORY_GROW, 0x40)
    t["memory.copy"] = Match("memory.copy", MatchKind.MEMORY_COPY, 10)
    t["memory.fill"] = Match("memory.fill", MatchKind.MEMORY_FILL, 11)
    t["memory.init"] = Match("memory.init", MatchKind.MEMORY_INIT, 8)
    t["data.drop"] = Match("data.drop", MatchKind.DATA_DROP, 9)
    // table
    t["table.get"] = Match("table.get", MatchKind.TABLE_GET, 0x25)
    t["table.set"] = Match("table.set", MatchKind.TABLE_SET, 0x26)
    t["table.size"] = Match("table.size", MatchKind.TABLE_SIZE, 16)
    t["table.grow"] = Match("table.grow", MatchKind.TABLE_GROW, 15)
    t["table.fill"] = Match("table.fill", MatchKind.TABLE_FILL, 17)
    t["table.copy"] = Match("table.copy", MatchKind.TABLE_COPY, 14)
    t["table.init"] = Match("table.init", MatchKind.TABLE_INIT, 12)
    t["elem.drop"] = Match("elem.drop", MatchKind.ELEM_DROP, 13)
    t["select"] = Match("select", MatchKind.SELECT)
    for ((name, op) in MEM_OPS) t[name] = Match(name, MatchKind.LOAD_STORE, op)
    for (op in WideArithmetic.entries) t[op.mnemonic] = Match(op.mnemonic, MatchKind.PLAIN_FC, op.subOpcode)
    for ((name, op) in SAT_OPS) t[name] = Match(name, MatchKind.PLAIN_FC, op)
    var code = 0x80
    for (mode in listOf("ceil", "floor", "trunc")) {
        fun variant(name: String) { t[name] = Match(name, MatchKind.PLAIN_FC, code++) }
        for (type in listOf("f32", "f64")) {
            for (op in listOf("sqrt", "add", "sub", "mul", "div")) variant("$type.${op}_$mode")
        }
        for (type in listOf("f32", "f64")) {
            for (src in listOf("i32_s", "i32_u", "i64_s", "i64_u")) variant("$type.convert_${mode}_$src")
            variant(if (type == "f32") "f32.demote_${mode}_f64" else "f64.promote_${mode}_f32")
        }
    }
    return t
}

internal fun matchMnemonic(text: String): Match? = MNEMONIC_TABLE[text]

private val MEM_OPS: Map<String, Int> = mapOf(
    "f32.load_f16" to 0x30fc, "f32.store_f16" to 0x31fc,
    "i32.load" to 0x28, "i64.load" to 0x29, "f32.load" to 0x2A, "f64.load" to 0x2B,
    "i32.load8_s" to 0x2C, "i32.load8_u" to 0x2D, "i32.load16_s" to 0x2E, "i32.load16_u" to 0x2F,
    "i64.load8_s" to 0x30, "i64.load8_u" to 0x31, "i64.load16_s" to 0x32, "i64.load16_u" to 0x33,
    "i64.load32_s" to 0x34, "i64.load32_u" to 0x35,
    "i32.store" to 0x36, "i64.store" to 0x37, "f32.store" to 0x38, "f64.store" to 0x39,
    "i32.store8" to 0x3A, "i32.store16" to 0x3B,
    "i64.store8" to 0x3C, "i64.store16" to 0x3D, "i64.store32" to 0x3E,
)

private val SAT_OPS: Map<String, Int> = mapOf(
    "i32.trunc_sat_f32_s" to 0, "i32.trunc_sat_f32_u" to 1,
    "i32.trunc_sat_f64_s" to 2, "i32.trunc_sat_f64_u" to 3,
    "i64.trunc_sat_f32_s" to 4, "i64.trunc_sat_f32_u" to 5,
    "i64.trunc_sat_f64_s" to 6, "i64.trunc_sat_f64_u" to 7,
)

private val MNEMONIC_TABLE = buildMnemonicTable()
