package io.heapy.kwasm.wat

import io.heapy.kwasm.wat.Sexpr.Node

/** The value type prefix and, for the explicit reference forms, the signed heap type. */
internal data class WatType(val code: Int, val heap: Long? = null)

internal val functionReference = WatType(0x70)

private val valueTypes = mapOf(
    "i32" to WatType(0x7f), "i64" to WatType(0x7e),
    "f32" to WatType(0x7d), "f64" to WatType(0x7c), "v128" to WatType(0x7b),
    "funcref" to functionReference, "externref" to WatType(0x6f),
    "anyref" to WatType(0x6e), "eqref" to WatType(0x6d), "i31ref" to WatType(0x6c),
    "structref" to WatType(0x6b), "arrayref" to WatType(0x6a), "exnref" to WatType(0x69),
    "nullref" to WatType(0x71), "nullexternref" to WatType(0x72),
    "nullfuncref" to WatType(0x73), "nullexnref" to WatType(0x74),
)

internal fun ModuleWriter.heapType(item: Sexpr): Long {
    val type = when (val name = item.symbol) {
        "none" -> "nullref"
        "nofunc" -> "nullfuncref"
        "noextern" -> "nullexternref"
        "noexn" -> "nullexnref"
        else -> "${name}ref"
    }
    val abstract = valueTypes[type]
    if (abstract != null) return abstract.code - 128L
    return typeIndices.resolve(item).toUInt().toLong()
}

internal fun ModuleWriter.valType(item: Sexpr?): WatType {
    if (item is Node && item.head == "ref") {
        val nullable = item.items.getOrNull(1).symbol == "null"
        if (item.items.size != (if (nullable) 3 else 2)) throw WatException("invalid reference type")
        val heap = heapType(item.items.last())
        if (nullable && heap < 0) return WatType(heap.toInt() + 128)
        return WatType(if (nullable) 0x63 else 0x64, heap)
    }
    return valueTypes[item.symbol] ?: throw WatException("expected value type at ${item?.pos}")
}

internal fun BinaryWriter.writeValType(type: WatType) {
    writeByte(type.code)
    if (type.heap != null) writeS64(type.heap)
}

/** Structure fields may be grouped, named, mutable, or packed. An array has one storage type. */
internal fun ModuleWriter.writeAggregateType(out: BinaryWriter, type: Node) {
    fun field(item: Sexpr) {
        val mutable = item is Node && item.head == "mut"
        val storage = if (mutable) {
            val parts = (item as Node).items
            if (parts.size != 2) throw WatException("expected one mutable storage type at ${item.pos}")
            parts[1]
        } else item
        when (storage.symbol) {
            "i8" -> out.writeByte(0x78)
            "i16" -> out.writeByte(0x77)
            else -> out.writeValType(valType(storage))
        }
        out.writeByte(if (mutable) 1 else 0)
    }
    if (type.head == "array") {
        if (type.items.size != 2) throw WatException("expected one array field at ${type.pos}")
        out.writeByte(0x5e)
        field(type.items[1])
        return
    }
    val fields = mutableListOf<Sexpr>()
    val names = mutableSetOf<String>()
    for (group in type.items.drop(1)) {
        if (group !is Node || group.head != "field") throw WatException("expected field at ${group.pos}")
        val name = group.items.getOrNull(1).identifier
        if (name == null) {
            fields.addAll(group.items.drop(1))
        } else {
            if (group.items.size != 3 || !names.add(name)) throw WatException("invalid field $name")
            fields += group.items[2]
        }
    }
    out.writeByte(0x5f).writeU32Int(fields.size)
    for (item in fields) field(item)
}
