package io.heapy.kwasm.component

import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.I64

internal enum class Encoding { UTF8, UTF16, COMPACT }

internal class Options {
    var encoding = Encoding.UTF8
    var pointer = Pointer.P32
        private set
    var memory: Ref? = null
        set(value) {
            field = value
            pointer = if ((value?.coreType as? MemoryType)?.limits?.indexType == IndexType.I64) Pointer.P64 else Pointer.P32
        }
    var realloc: Ref? = null
    var post: Ref? = null
    var callback: Ref? = null
    var async = false

    fun requireStorage(memory: Boolean, realloc: Boolean) {
        valid(!memory || this.memory != null) { "canonical operation requires memory" }
        valid(!realloc || this.realloc != null) { "canonical operation requires realloc" }
    }
}

internal class Lift(val function: Ref, val type: Signature, val options: Options) : Definition
internal class Lower(val function: Ref, val type: Signature, val options: Options) : Definition
internal class Builtin(
    val op: Int,
    val options: Options = Options(),
    val resource: Resource? = null,
    val data: Wire? = null,
    val table: Ref? = null,
    val slot: Int = 0,
    val entryType: FuncType? = null,
) : Definition

private fun Decoder.options(lift: Boolean = false): Options {
    val result = Options()
    var seen = 0
    repeat(count()) {
        val tag = byte()
        if (tag > 7) malformed("unknown canonical option $tag")
        val bit = 1 shl maxOf(2, tag)
        valid((seen and bit) == 0) { "duplicate canonical option $tag" }
        seen = seen or bit
        when (tag) {
            0, 1, 2 -> result.encoding = Encoding.entries[tag]
            3 -> result.memory = read(Sort.MEMORY)
            4 -> result.realloc = read(Sort.CORE_FUNC)
            5 -> result.post = read(Sort.CORE_FUNC)
            6 -> result.async = true
            7 -> result.callback = read(Sort.CORE_FUNC).also {
                valid(it.funcType == FuncType(List(3) { I32 }, listOf(I32))) { "invalid callback type" }
            }
        }
    }
    valid(result.callback == null || lift && result.async) { "callback requires async lift" }
    valid(result.post == null || lift && !result.async) { "post-return requires synchronous lift" }
    result.realloc?.let {
        valid(result.memory != null) { "realloc without memory" }
        val type = result.pointer.type
        valid(it.funcType == FuncType(List(4) { type }, listOf(type))) { "invalid realloc type" }
    }
    return result
}

private fun Decoder.lift() {
    expect(0)
    val source = read(Sort.CORE_FUNC)
    val options = options(lift = true)
    val type = typeIndex<Signature>()
    val core = type.coreSignature(true, options)
    valid(source.funcType == core) { "lift expected $core, found ${source.funcType}" }
    options.post?.let {
        valid(it.funcType == FuncType(core.results, emptyList())) { "invalid post-return type" }
    }
    scope.add(Ref(Port(Sort.FUNCTION, type)), Lift(source, type, options))
}

private fun Decoder.lower() {
    expect(0)
    val source = read(Sort.FUNCTION)
    val options = options()
    val type = source.shape as Signature
    val core = type.coreSignature(false, options)
    scope.add(Ref(Port(Sort.CORE_FUNC, CoreType(core))), Lower(source, type, options))
}

private fun Decoder.cancelOptions(): Options = Options().also { it.async = optional { true } ?: false }

internal fun Decoder.canonical() {
    val op = byte()
    fun builtin(n: Int, result: Boolean, item: Builtin = Builtin(op)) {
        val signature = coreFunction(List(n) { I32 }, if (result) listOf(I32) else emptyList())
        scope.add(Ref(signature), item)
    }
    when (op) {
        0 -> lift()
        1 -> lower()
        2, 3, 4 -> {
            val resource = typeIndex<Resource>()
            valid(op == 3 || resource.local) { "resource representation is private to its defining component" }
            builtin(1, op != 3, Builtin(op, resource = resource))
        }
        0x05, 0x24, 0x25 -> builtin(0, false)
        0x06 -> builtin(1, true, Builtin(op, cancelOptions()))
        0x09 -> {
            val result = result()
            val options = options()
            valid(!options.async && options.realloc == null) { "invalid task.return option" }
            val flat = result.layout(options.pointer).flat
            val indirect = flat.size > 16
            options.requireStorage(indirect || result.hasPointer, false)
            scope.add(Ref(coreFunction(if (indirect) listOf(options.pointer.type) else flat, emptyList())), Builtin(op, options, data = result))
        }
        0x0a, 0x0b -> {
            val type = when (byte()) {
                0x7f -> I32
                0x7e -> I64
                else -> malformed("invalid context type")
            }
            valid(plan.contextType == null || plan.contextType == type) { "mixed context widths" }
            plan.contextType = type
            val index = index()
            valid(index in 0..1) { "unknown context slot" }
            val signature = if (op == 0x0a) coreFunction(emptyList(), listOf(type)) else coreFunction(listOf(type), emptyList())
            scope.add(Ref(signature), Builtin(op, slot = index))
        }
        0x0c, 0x29, in 0x2a..0x2d -> {
            expect(0)
            builtin(if (op < 0x2a) 0 else 1, true)
        }
        0x0d, 0x22, 0x28 -> builtin(1, false)
        in 0x0e..0x1b -> {
            val t = typeIndex<Wire>()
            val stream = op < 0x15
            valid(t.kind == (if (stream) Kind.STREAM else Kind.FUTURE)) { "wrong channel type" }
            when (val action = (op - 0x0e) % 7) {
                0 -> scope.add(Ref(coreFunction(emptyList(), listOf(I64))), Builtin(op, data = t))
                1, 2 -> {
                    val options = options()
                    val element = t.parts.single()
                    options.requireStorage(element.kind != Kind.UNIT, action == 1 && element.hasPointer)
                    val addr = options.pointer.type
                    val signature = if (stream) coreFunction(listOf(I32, addr, addr), listOf(addr))
                    else coreFunction(listOf(I32, addr), listOf(I32))
                    scope.add(Ref(signature), Builtin(op, options, data = t))
                }
                3, 4 -> builtin(1, true, Builtin(op, cancelOptions(), data = t))
                5, 6 -> builtin(1, false, Builtin(op, data = t))
            }
        }
        0x1f, 0x26 -> builtin(0, true)
        0x20, 0x21 -> {
            expect(0)
            val options = Options().also { it.memory = read(Sort.MEMORY) }
            val signature = coreFunction(listOf(I32, options.pointer.type), listOf(I32))
            scope.add(Ref(signature), Builtin(op, options))
        }
        0x23 -> builtin(2, false)
        0x27 -> {
            val entry = (read(Sort.CORE_TYPE).shape as? CoreType)?.type as? FuncType
                ?: invalid("expected thread function type")
            val arg = entry.params.singleOrNull()
            valid((arg == I32 || arg == I64) && entry.results.isEmpty()) { "invalid thread entry type" }
            val table = read(Sort.TABLE)
            val target = table.coreType as TableType
            valid(target.element == FuncRefType) { "thread.new-indirect requires a funcref table" }
            val index = if (target.limits.indexType == IndexType.I64) I64 else I32
            val signature = coreFunction(listOf(index, entry.params.single()), listOf(I32))
            scope.add(Ref(signature), Builtin(op, table = table, entryType = entry))
        }
        else -> malformed("unsupported canonical operation 0x${op.toString(16)}")
    }
}
