import kotlin.jvm.JvmInline

@JvmInline
private value class Packed(val bits: Long)

private value class Instruction(val descriptor: Int, val immediate: Int)
private data class DataInstruction(val descriptor: Int, val immediate: Int)

private value class Site(val pc: Int, val height: Int, val offset: Int, val recovery: Int, val after: Int)
private data class DataSite(val pc: Int, val height: Int, val offset: Int, val recovery: Int, val after: Int)

private fun packed(i: Int) = Packed((i.toLong() shl 32) or 65L)

/** Compare the fields of IrInstruction and RegisterSite. Keep the array live through both readings. */
fun probe(args: Array<String>, bytes: () -> Long) {
    val size = args[1].toInt()
    val before = bytes()
    val body: Any = when (args[0]) {
        "packed" -> LongArray(size) { packed(it).bits }
        "inline" -> Array(size) { packed(it) }
        "full" -> Array(size) { Instruction(65, it) }
        "data" -> Array(size) { DataInstruction(65, it) }
        "site-full" -> Array(size) { Site(it, 1, 0, -1, 65) }
        "site-data" -> Array(size) { DataSite(it, 1, 0, -1, 65) }
        else -> error("unknown encoding")
    }
    val used = bytes() - before
    val last = when (body) {
        is LongArray -> Packed(body.last())
        is Array<*> -> when (val item = body.last()) {
            is Instruction -> Packed((item.immediate.toLong() shl 32) or item.descriptor.toLong())
            is DataInstruction -> Packed((item.immediate.toLong() shl 32) or item.descriptor.toLong())
            is Site -> Packed((item.pc.toLong() shl 32) or item.after.toLong())
            is DataSite -> Packed((item.pc.toLong() shl 32) or item.after.toLong())
            is Packed -> item
            else -> error("unknown element")
        }
        else -> error("unknown array")
    }
    check(last == packed(size - 1))
    println(used)
}
