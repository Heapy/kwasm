package io.heapy.kwasm.wat

import io.heapy.kwasm.wat.Sexpr.*

/** Compose the WAT module fields used by the test and benchmark fixtures into a Wasm binary. */
public class WatComposer(private val module: Node, private val numericData: Boolean = false) {
    public fun compose(): ByteArray {
        val items = module.items
        val fields = when {
            module.head != "module" -> items
            items.getOrNull(1).identifier != null -> items.drop(2)
            else -> items.drop(1)
        }
        return ModuleWriter(numericData).compose(fields)
    }

    public companion object {
        /** [numericData] permits numeric and SIMD lists in data segments. */
        public fun compose(src: String, numericData: Boolean = false): ByteArray {
            val forms = SexprReader(WatLexer(src).tokens).readAll()
            val module = forms.singleOrNull() as? Node
            val root = module?.takeIf { it.head == "module" } ?: Node(0, forms)
            return WatComposer(root, numericData).compose()
        }
    }
}

internal val Sexpr?.symbol: String? get() = (this as? Sym)?.text
internal val Sexpr?.identifier: String? get() = symbol?.takeIf { it.startsWith('$') }
internal val Sexpr?.head: String? get() = (this as? Node)?.items?.firstOrNull().symbol
internal fun Sexpr?.expectSymbol(): String = symbol ?: throw WatException("expected symbol")
private fun Sexpr?.expectName(): String = (this as? Str)?.name() ?: throw WatException("expected name")
internal fun Sexpr?.expectNode(): Node = this as? Node ?: throw WatException("expected list")
internal fun Node.argument(): Sexpr {
    if (items.size != 2) throw WatException("expected one argument for $head at $pos")
    return items[1]
}

internal class IndexSpace(private val kind: String) {
    private val names = mutableMapOf<String, Int>()
    private var size = 0

    fun define(name: String?): Int {
        if (name != null && names.put(name, size) != null) throw WatException("duplicate $kind $name")
        return size++
    }

    fun resolve(item: Sexpr): Int {
        val name = item.identifier ?: return parseIndex(item.expectSymbol())
        return names[name] ?: throw WatException("unknown $kind $name")
    }
}

private fun <T> BinaryWriter.section(id: Int, entries: List<T>, emit: BinaryWriter.(T) -> Unit) {
    if (entries.isEmpty()) return
    writeSection(id) {
        writeU32Int(entries.size)
        for (entry in entries) emit(entry)
    }
}

/** A fresh set of index spaces per composition. All references are resolved after collecting names. */
internal class ModuleWriter(private val numericData: Boolean) {
    val typeIndices = IndexSpace("type")
    val structFields = mutableMapOf<Int, IndexSpace>()
    val functions = IndexSpace("function")
    val tables = IndexSpace("table")
    val memories = IndexSpace("memory")
    val globals = IndexSpace("global")
    val tags = IndexSpace("tag")
    val elements = IndexSpace("element segment")
    val data = IndexSpace("data segment")
    var needsDataCount = false

    private val externals = mapOf(
        "func" to functions, "table" to tables, "memory" to memories, "global" to globals, "tag" to tags,
    )
    private val types = mutableListOf<Signature?>()
    private val typeBytes = BinaryWriter()
    private var groupCount = 0
    private val typeLookup = mutableMapOf<Signature, Int>()
    private val importBytes = BinaryWriter()
    private var importGroups = 0
    private val funcs = mutableListOf<Func>()
    private val tableTypes = mutableListOf<Table>()
    private val memoryTypes = mutableListOf<Memory>()
    private val tagTypes = mutableListOf<Int>()
    private val globalDefs = mutableListOf<Global>()
    private val exports = mutableListOf<Export>()
    private val elems = mutableListOf<Elem>()
    private val segments = mutableListOf<Data>()
    private var start: Sexpr? = null

    private data class Signature(val params: List<WatType>, val results: List<WatType>)
    private class Export(val name: String, val kind: String, val target: Sexpr)
    private class Func(
        val header: List<Sexpr>,
        val locals: List<Pair<String?, WatType>>,
        val body: List<Sexpr>,
    )
    private class Global(val type: WatType, val mutable: Boolean, val init: List<Sexpr>)
    private class Table(
        val refType: WatType,
        val min: ULong,
        val max: ULong?,
        val is64: Boolean,
        val init: List<Sexpr> = emptyList(),
    )
    private class Memory(
        val min: ULong, val max: ULong?, val is64: Boolean, val shared: Boolean, val exponent: Int?,
    )
    private class Data(val memory: Sexpr?, val offset: List<Sexpr>?, val bytes: ByteArray)
    private class Elem(
        val table: Sexpr?,
        val offset: List<Sexpr>?,
        val declarative: Boolean,
        val refType: WatType?, // null denotes the compact vector of function indices
        val entries: List<Sexpr>,
    )

    fun compose(fields: List<Sexpr>): ByteArray {
        // Explicit types occupy the leading indices, even if a type use precedes its declaration.
        val groups = fields.filter { it.head == "type" || it.head == "rec" }
        for (group in groups) {
            for (type in declarations(group)) {
                if (type.head != "type") throw WatException("expected type declaration at ${type.pos}")
                typeIndices.define(type.expectNode().items.getOrNull(1).identifier)
            }
        }
        for (group in groups) {
            val declarations = declarations(group)
            groupCount++
            if (group.head == "rec") typeBytes.writeByte(0x4e).writeU32Int(declarations.size)
            for (type in declarations) writeType(type.expectNode(), declarations.size == 1)
        }
        for (field in fields) {
            val node = field.expectNode()
            when (val kind = node.head) {
                "type", "rec" -> Unit
                "import" -> importGroup(node)
                in externals -> declaration(node)
                "export" -> {
                    val desc = node.items.getOrNull(2).expectNode()
                    exports += Export(node.items[1].expectName(), desc.items.firstOrNull().expectSymbol(), desc.argument())
                }
                "start" -> {
                    if (start != null) throw WatException("duplicate start")
                    start = node.argument()
                }
                "elem" -> element(node.items)
                "data" -> dataSegment(node.items)
                else -> throw WatException("unsupported module field $kind")
            }
        }
        return emit()
    }

    private fun declarations(group: Sexpr): List<Sexpr> =
        if (group.head == "rec") group.expectNode().items.drop(1) else listOf(group)

    private fun writeType(type: Node, singleton: Boolean) {
        val start = if (type.items.getOrNull(1).identifier == null) 1 else 2
        var parts = type.items.drop(start)
        var reusable = singleton
        if (parts.singleOrNull().head == "sub") {
            val sub = parts.single().expectNode()
            val final = sub.items.getOrNull(1).symbol == "final"
            parts = sub.items.drop(if (final) 2 else 1)
            val supers = parts.takeWhile { it is Sym }
            typeBytes.writeByte(if (final) 0x4f else 0x50).writeU32Int(supers.size)
            for (parent in supers) typeBytes.writeU32Int(typeIndices.resolve(parent))
            reusable = reusable && final && supers.isEmpty()
            parts = parts.drop(supers.size)
        }
        var position = 0
        fun clause(name: String, opcode: Int) {
            val node = parts.getOrNull(position)
            if (node.head != name) return
            typeBytes.writeByte(opcode).writeU32Int(typeIndices.resolve(node.expectNode().argument()))
            position++
        }
        clause("describes", 0x4c)
        clause("descriptor", 0x4d)
        if (parts.size != position + 1) throw WatException("expected one type body at ${type.pos}")
        val body = parts[position].expectNode()
        val index = types.size
        when (body.head) {
            "func" -> {
                val signature = signature(body.items.drop(1))
                types += signature
                writeSignature(signature)
                // An implicit function type is an independent, final singleton.
                // Its references cannot bind a variable of an earlier group.
                if (reusable && signature.params.none { it.heap == index.toLong() } &&
                    signature.results.none { it.heap == index.toLong() } && signature !in typeLookup
                ) typeLookup[signature] = index
            }
            "cont" -> {
                val function = typeIndices.resolve(body.argument())
                typeBytes.writeByte(0x5d).writeS64(function.toUInt().toLong())
                types.add(null)
            }
            "struct", "array" -> {
                types.add(null)
                writeAggregateType(typeBytes, body, index)
            }
            else -> throw WatException("unsupported composite type at ${body.pos}")
        }
    }

    private fun writeSignature(signature: Signature) {
        typeBytes.writeByte(0x60).writeU32Int(signature.params.size)
        for (p in signature.params) typeBytes.writeValType(p)
        typeBytes.writeU32Int(signature.results.size)
        for (r in signature.results) typeBytes.writeValType(r)
    }

    private fun beginImport(node: Node) {
        if (funcs.isNotEmpty() || tableTypes.isNotEmpty() || memoryTypes.isNotEmpty() ||
            globalDefs.isNotEmpty() || tagTypes.isNotEmpty()
        ) throw WatException("imports must precede definitions")
        importGroups++
        importBytes.writeName(node.items.getOrNull(1).expectName())
    }

    private fun importGroup(node: Node) {
        beginImport(node)
        val items = node.items
        if (items.getOrNull(2) is Str) {
            if (items.size != 4) throw WatException("expected one import type")
            importBytes.writeName(items[2].expectName())
            declaration(items[3].expectNode(), external = true)
            return
        }
        // Empty field followed by a single-byte discriminator. A trailing
        // external type also contributes implicit types for an empty group.
        val shared = items.size > 2 && items.last().head != "item"
        val end = if (shared) items.lastIndex else items.size
        importBytes.writeByte(0).writeByte(if (shared) 0x7e else 0x7f)
        if (shared) declaration(items.last().expectNode(), external = true, copies = end - 2)
        importBytes.writeU32Int(end - 2)
        for (i in 2 until end) {
            val item = items[i].expectNode()
            if (item.head != "item" || item.items.size != (if (shared) 2 else 3)) {
                throw WatException("inconsistent compact import item at ${item.pos}")
            }
            importBytes.writeName(item.items[1].expectName())
            if (!shared) declaration(item.items[2].expectNode(), external = true)
        }
    }

    private fun declaration(node: Node, external: Boolean = false, copies: Int? = null) {
        val items = node.items
        val kind = items.firstOrNull().expectSymbol()
        val space = externals[kind] ?: throw WatException("unsupported import kind $kind")
        val name = items.getOrNull(1).identifier
        val index = if (copies == null) space.define(name) else {
            if (name != null) throw WatException("identifier not allowed in shared import type")
            repeat(copies) { space.define(null) }
            -1
        }
        var i = if (name == null) 1 else 2
        while (!external && items.getOrNull(i).head == "export") {
            val export = items[i++].expectNode()
            exports += Export(export.argument().expectName(), kind, Sym(node.pos, index.toString()))
        }
        val inline = !external && items.getOrNull(i).head == "import"
        if (inline) {
            val import = items[i++].expectNode()
            if (import.items.size != 3) throw WatException("expected module and field for inline import")
            beginImport(import)
            importBytes.writeName(import.items[2].expectName())
        }
        val exact = kind == "func" && items.getOrNull(i).head == "exact"
        val body = if (exact) {
            if (!(inline || external) || items.size != i + 1) throw WatException("exact requires a function import")
            items[i].expectNode().items.drop(1)
        } else items.drop(i)
        val descriptor = if (inline || external) importBytes.writeByte(if (exact) 0x20 else externalKind(kind)) else null
        when (kind) {
            "func" -> {
                val header = body.takeWhile { it.isTypeUse() }
                if (descriptor != null) {
                    if (body.size != header.size) throw WatException("imported function has a body")
                    descriptor.writeU32Int(typeUse(header))
                } else {
                    val rest = body.drop(header.size)
                    val locals = rest.takeWhile { it.head == "local" }
                    funcs += Func(header, bindings(locals, "local"), rest.drop(locals.size))
                }
            }
            "table" -> {
                if (descriptor != null && body.lastOrNull().head == "elem") throw WatException("inline elements in import")
                val table = table(body, index)
                if (descriptor != null && table.init.isNotEmpty()) throw WatException("initializer in imported table")
                if (descriptor == null) tableTypes += table else descriptor.writeTable(table)
            }
            "memory" -> {
                if (descriptor != null && body.lastOrNull().head == "data") throw WatException("inline data in import")
                val memory = memory(body, index)
                if (descriptor == null) memoryTypes += memory else descriptor.writeMemory(memory)
            }
            "tag" -> {
                val type = typeUse(body)
                if (descriptor == null) tagTypes += type else descriptor.writeByte(0).writeU32Int(type)
            }
            "global" -> {
                val mutable = body.firstOrNull().head == "mut"
                val type = if (mutable) body.first().expectNode().argument() else body.firstOrNull()
                val global = Global(valType(type), mutable, body.drop(1))
                if (descriptor != null && global.init.isNotEmpty()) throw WatException("imported global has an initializer")
                if (descriptor == null) globalDefs += global else descriptor.writeGlobal(global)
            }
        }
    }

    private fun bindings(nodes: List<Sexpr>, kind: String): List<Pair<String?, WatType>> = buildList {
        for (item in nodes) {
            if (item.head != kind) continue
            val items = item.expectNode().items
            val name = items.getOrNull(1).identifier
            if (name != null) {
                if (kind == "result") throw WatException("a result cannot be named")
                if (items.size != 3) throw WatException("expected one type for $kind $name")
                add(name to valType(items[2]))
            } else {
                for (i in 1 until items.size) add(null to valType(items[i]))
            }
        }
    }

    private fun signature(items: List<Sexpr>, allowNames: Boolean = true): Signature {
        var results = false
        for (item in items) {
            when (item.head) {
                "param" -> {
                    if (results) throw WatException("parameter after result at ${item.pos}")
                    if (!allowNames && item.expectNode().items.getOrNull(1).identifier != null) {
                        throw WatException("named parameter in instruction signature at ${item.pos}")
                    }
                }
                "result" -> results = true
                else -> throw WatException("unexpected signature item at ${item.pos}")
            }
        }
        return Signature(bindings(items, "param").map { it.second }, bindings(items, "result").map { it.second })
    }

    fun typeUse(items: List<Sexpr>, allowNames: Boolean = true): Int {
        val explicit = (items.firstOrNull() as? Node)?.takeIf { it.head == "type" }
        val sig = signature(if (explicit == null) items else items.drop(1), allowNames)
        if (explicit != null) {
            val index = typeIndices.resolve(explicit.argument())
            if (items.size > 1 && types.getOrNull(index) != sig) throw WatException("type use differs from type $index")
            return index
        }
        return typeLookup.getOrPut(sig) {
            groupCount++
            writeSignature(sig)
            types += sig
            types.lastIndex
        }
    }

    private fun withoutAddressType(items: List<Sexpr>): List<Sexpr> = when (items.firstOrNull().symbol) {
        "i32", "i64" -> items.drop(1)
        else -> items
    }

    private fun table(declaration: List<Sexpr>, index: Int): Table {
        val is64 = declaration.firstOrNull().symbol == "i64"
        val items = withoutAddressType(declaration)
        val inline = items.lastOrNull()?.takeIf { it.head == "elem" } as? Node
        if (inline != null) {
            if (items.size != 2) throw WatException("invalid inline table")
            val refType = referenceType(items.first())
            val entries = inline.items.drop(1)
            val expressions = refType != functionReference || entries.firstOrNull() is Node
            elements.define(null)
            elems += Elem(
                Sym(inline.pos, index.toString()), zeroOffset(is64), false,
                if (expressions) refType else null, entries,
            )
            val size = entries.size.toULong()
            return Table(refType, size, size, is64)
        }
        val limits = items.takeWhile { it.symbol?.firstOrNull()?.isDigit() == true }.map { parseNat(it.expectSymbol()) }
        if (limits.size !in 1..2) throw WatException("invalid table limits")
        val refType = referenceType(items.getOrNull(limits.size))
        return Table(refType, limits.first(), limits.getOrNull(1), is64, items.drop(limits.size + 1))
    }

    private fun memory(declaration: List<Sexpr>, index: Int): Memory {
        val is64 = declaration.firstOrNull().symbol == "i64"
        val body = withoutAddressType(declaration)
        val inline = body.lastOrNull()?.takeIf { it.head == "data" } as? Node
        var items = if (inline == null) body else body.dropLast(1)
        val exponent = if (items.lastOrNull().head == "pagesize") {
            val size = parseNat(items.last().expectNode().argument().expectSymbol())
            if (size == 0uL || size > UInt.MAX_VALUE.toULong() || size.countOneBits() != 1) {
                throw WatException("invalid custom page size")
            }
            items = items.dropLast(1)
            size.countTrailingZeroBits()
        } else null
        if (inline != null) {
            if (items.isNotEmpty()) throw WatException("invalid inline memory")
            val bytes = dataBytes(inline.items.drop(1))
            data.define(null)
            segments += Data(Sym(inline.pos, index.toString()), zeroOffset(is64), bytes)
            val pageSize = 1uL shl (exponent ?: 16)
            val pages = (bytes.size.toULong() + pageSize - 1uL) / pageSize
            return Memory(pages, pages, is64, false, exponent)
        }
        val shared = items.lastOrNull().symbol == "shared"
        val limits = (if (shared) items.dropLast(1) else items).map { parseNat(it.expectSymbol()) }
        if (limits.size !in 1..2) throw WatException("invalid memory limits")
        return Memory(limits.first(), limits.getOrNull(1), is64, shared, exponent)
    }

    private fun zeroOffset(is64: Boolean = false) =
        listOf(Sym(0, if (is64) "i64.const" else "i32.const"), Sym(0, "0"))

    private fun expression(item: Sexpr, wrapper: String): List<Sexpr> =
        if (item.head == wrapper) item.expectNode().items.drop(1) else listOf(item)

    private fun dataBytes(items: List<Sexpr>): ByteArray {
        val bytes = BinaryWriter()
        for (item in items) {
            when {
                item is Str -> bytes.writeBytes(item.bytes())
                numericData && item is Node -> bytes.writeDataList(item)
                else -> throw WatException("expected data string")
            }
        }
        return bytes.toByteArray()
    }

    private fun dataSegment(items: List<Sexpr>) {
        val name = items.getOrNull(1).identifier
        data.define(name)
        var i = if (name == null) 1 else 2
        val memory = if (items.getOrNull(i).head == "memory") items[i++].expectNode().argument() else null
        val first = items.getOrNull(i)
        val offset = if (first is Node && !isDataList(first.head)) expression(items[i++], "offset") else null
        if (memory != null && offset == null) throw WatException("expected data offset")
        segments += Data(memory, offset, dataBytes(items.drop(i)))
    }

    private fun element(items: List<Sexpr>) {
        val name = items.getOrNull(1).identifier
        elements.define(name)
        var i = if (name == null) 1 else 2
        val table = if (items.getOrNull(i).head == "table") items[i++].expectNode().argument() else null
        val declarative = items.getOrNull(i).symbol == "declare"
        if (declarative) i++
        val offset = if (!declarative && items.getOrNull(i) is Node && items[i].head != "ref") expression(items[i++], "offset") else null
        if (table != null && offset == null) throw WatException("expected element offset")
        val type = items.getOrNull(i)
        val refType = when {
            type.symbol == "func" -> { i++; null }
            type.head == "ref" || type.symbol?.endsWith("ref") == true -> valType(items[i++])
            else -> null
        }
        elems += Elem(table, offset, declarative, refType, items.drop(i))
    }

    private fun externalKind(kind: String): Int = when (kind) {
        "func" -> 0
        "table" -> 1
        "memory" -> 2
        "global" -> 3
        "tag" -> 4
        else -> throw WatException("unknown external kind $kind")
    }

    private fun BinaryWriter.writeTable(table: Table) {
        if (table.init.isNotEmpty()) writeByte(0x40).writeByte(0)
        writeValType(table.refType)
        val flags = if (table.max == null) 0 else 1
        writeByte(if (table.is64) flags or 4 else flags)
        writeU64(table.min)
        table.max?.let { writeU64(it) }
        if (table.init.isNotEmpty()) writeExpression(table.init)
    }

    private fun BinaryWriter.writeMemory(memory: Memory) {
        var flags = if (memory.max == null) 0 else 1
        if (memory.shared) flags = flags or 2
        if (memory.is64) flags = flags or 4
        if (memory.exponent != null) flags = flags or 8
        writeByte(flags)
        writeU64(memory.min)
        memory.max?.let { writeU64(it) }
        memory.exponent?.let { writeU32Int(it) }
    }

    private fun BinaryWriter.writeGlobal(global: Global) {
        writeValType(global.type)
        writeByte(if (global.mutable) 1 else 0)
    }

    private fun BinaryWriter.writeExpression(items: List<Sexpr>) {
        InstrWriter(this, this@ModuleWriter).writeSeq(items)
        writeByte(0x0b)
    }

    private fun BinaryWriter.writeElem(elem: Elem) {
        val table = elem.table?.let(tables::resolve) ?: 0
        val mode = when {
            elem.declarative -> 3
            elem.offset == null -> 1
            table != 0 || (elem.refType != null && elem.refType != functionReference) -> 2
            else -> 0
        }
        // Flags 0..3 have function indices. Flags 4..7 contain initializer expressions.
        writeByte(if (elem.refType == null) mode else mode or 4)
        if (mode == 2) writeU32Int(table)
        if (elem.offset != null) writeExpression(elem.offset)
        if (mode != 0) {
            if (elem.refType == null) writeByte(0) else writeValType(elem.refType)
        }
        writeU32Int(elem.entries.size)
        for (entry in elem.entries) {
            if (elem.refType == null) writeU32Int(functions.resolve(entry))
            else if (entry is Sym) writeExpression(listOf(Sym(entry.pos, "ref.func"), entry))
            else writeExpression(expression(entry, "item"))
        }
    }

    private fun BinaryWriter.writeData(segment: Data) {
        val memory = segment.memory?.let(memories::resolve) ?: 0
        val mode = when {
            segment.offset == null -> 1
            memory != 0 -> 2
            else -> 0
        }
        writeByte(mode)
        if (mode == 2) writeU32Int(memory)
        if (segment.offset != null) writeExpression(segment.offset)
        writeU32Int(segment.bytes.size)
        writeBytes(segment.bytes)
    }

    private fun BinaryWriter.writeFunction(func: Func, typeIndex: Int) {
        val body = BinaryWriter()
        val locals = func.locals
        var groups = 0
        for (i in locals.indices) {
            if (i == 0 || locals[i].second != locals[i - 1].second) groups++
        }
        body.writeU32Int(groups)
        var i = 0
        while (i < locals.size) {
            val type = locals[i].second
            val start = i++
            while (i < locals.size && locals[i].second == type) i++
            body.writeU32Int(i - start)
            body.writeValType(type)
        }
        val writer = InstrWriter(body, this@ModuleWriter)
        val params = if (func.header.any { it.head == "param" }) {
            bindings(func.header, "param")
        } else {
            types.getOrNull(typeIndex)?.params.orEmpty().map { null to it }
        }
        writer.setLocals(params + locals)
        writer.writeSeq(func.body)
        body.writeByte(0x0b)
        writeU32Int(body.size())
        writeBytes(body.toByteArray())
    }

    private fun emit(): ByteArray {
        // Blocks and indirect calls can introduce new signatures. Encode the bodies
        // before writing the type section, also noting any use of data indices.
        val code = BinaryWriter()
        val functionTypes = mutableListOf<Int>()
        code.section(10, funcs) {
            val type = typeUse(it.header)
            functionTypes += type
            writeFunction(it, type)
        }

        val out = BinaryWriter()
        out.writeBytes(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
        if (groupCount != 0) {
            out.writeSection(1) {
                writeU32Int(groupCount)
                writeBytes(typeBytes.toByteArray())
            }
        }
        if (importGroups > 0) out.writeSection(2) {
            writeU32Int(importGroups)
            writeBytes(importBytes.toByteArray())
        }
        out.section(3, functionTypes) { writeU32Int(it) }
        out.section(4, tableTypes) { writeTable(it) }
        out.section(5, memoryTypes) { writeMemory(it) }
        out.section(13, tagTypes) { writeByte(0).writeU32Int(it) }
        out.section(6, globalDefs) {
            writeGlobal(it)
            writeExpression(it.init)
        }
        out.section(7, exports) {
            writeName(it.name)
            writeByte(externalKind(it.kind))
            writeU32Int(externals.getValue(it.kind).resolve(it.target))
        }
        start?.let { target -> out.writeSection(8) { writeU32Int(functions.resolve(target)) } }
        out.section(9, elems) { writeElem(it) }
        if (needsDataCount) out.writeSection(12) { writeU32Int(segments.size) }
        out.writeBytes(code.toByteArray())
        out.section(11, segments) { writeData(it) }
        return out.toByteArray()
    }
}

internal fun Sexpr?.isTypeUse(): Boolean = when (head) {
    "type", "param", "result" -> true
    else -> false
}
