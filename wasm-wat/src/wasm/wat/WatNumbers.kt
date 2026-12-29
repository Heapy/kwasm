package io.heapy.kwasm.wat

private fun String.digits(radix: Int): String {
    if (isEmpty() || first() == '_' || last() == '_' || "__" in this ||
        any { it != '_' && it.digitToIntOrNull(radix) == null }
    ) throw WatException("invalid base-$radix digits '$this'")
    return replace("_", "")
}

private fun String.magnitude(): ULong {
    val value = if (startsWith("0x")) {
        substring(2).digits(16).toULongOrNull(16)
    } else {
        digits(10).toULongOrNull()
    }
    return value ?: throw WatException("integer out of range $this")
}

internal fun parseNat(text: String): ULong = text.magnitude()

internal fun parseIndex(text: String): Int {
    val value = parseNat(text)
    if (value > UInt.MAX_VALUE.toULong()) throw WatException("index out of range $text")
    return value.toInt()
}

private fun String.unsigned(): String = if (startsWith('-') || startsWith('+')) substring(1) else this

/** Positive integer literals may use all bits. Negative literals have to fit the signed range. */
internal fun integerBits(text: String, width: Int): Long {
    val negative = text.startsWith('-')
    val value = text.unsigned().magnitude()
    val max = if (negative) 1uL shl (width - 1) else ULong.MAX_VALUE shr (64 - width)
    if (value > max) throw WatException("i$width constant out of range $text")
    return if (negative) -value.toLong() else value.toLong()
}

internal fun floatBits(text: String, width: Int): Long {
    val value = text.unsigned()
    val sign = if (text.startsWith('-')) 1L shl (width - 1) else 0L
    val fraction = when (width) { 16 -> 10; 32 -> 23; else -> 52 }
    val bias = (1 shl (width - fraction - 2)) - 1
    val infinity = (2L * bias + 1) shl fraction
    when {
        value == "inf" -> return sign or infinity
        value == "nan" -> return sign or infinity or (1L shl (fraction - 1))
        value.startsWith("nan:0x") -> {
            val payload = parseNat(value.substringAfter(':'))
            if (payload !in 1uL until (1uL shl fraction)) throw WatException("invalid NaN payload $text")
            return sign or infinity or payload.toLong()
        }
    }
    val bits = if (value.startsWith("0x")) {
        hexFloat(value.substring(2), fraction, bias)
    } else {
        if (value.isEmpty() || value.first() !in '0'..'9' || value.any { it !in "0123456789_+-.eE" }) {
            throw WatException("invalid float $text")
        }
        for (i in value.indices) {
            if (value[i] == '_' && (value[i - 1] !in '0'..'9' || value.getOrNull(i + 1)?.isDigit() != true)) {
                throw WatException("invalid digit separator in $text")
            }
        }
        val decimal = value.replace("_", "")
        when (width) {
            16 -> decimalHalf(decimal)
            32 -> decimal.toFloatOrNull()?.toRawBits()?.toLong()
            else -> decimal.toDoubleOrNull()?.toRawBits()
        }
    } ?: throw WatException("invalid float $text")
    if (bits >= infinity) throw WatException("f$width constant out of range $text")
    return sign or bits
}

// Every binary16 midpoint is an exact multiple of 2^-25. Compare against
// those boundaries in decimal so extra digits survive even a binary64 tie.
private fun decimalHalf(text: String): Long {
    val parts = text.split('e', 'E', limit = 2)
    val power = parts.getOrNull(1)?.let {
        val n = it.unsigned().digits(10).toIntOrNull() ?: Int.MAX_VALUE
        if (it.startsWith('-')) -n else n
    } ?: 0
    val whole = parts[0].substringBefore('.').digits(10)
    val fraction = parts[0].substringAfter('.', "").let { if (it.isEmpty()) "" else it.digits(10) }
    val all = whole + fraction
    val first = all.indexOfFirst { it != '0' }
    if (first < 0) return 0L
    val point = whole.length.toLong() - first + power
    if (point < -7) return 0L
    if (point > 5) throw WatException("f16 constant out of range $text")
    val digits = "0".repeat(5 - point.toInt()) + all.substring(first)
    val integer = digits.take(5).padEnd(5, '0').toLong()
    val decimal = digits.drop(5).trimEnd('0')

    fun aboveMidpoint(lower: Int): Boolean {
        val e = lower ushr 10
        val significand = if (e == 0) lower else 1024 + (lower and 1023)
        val midpoint = (2L * significand + 1) shl maxOf(0, e - 1)
        if (integer != midpoint ushr 25) return integer > (midpoint ushr 25)
        var remainder = midpoint and 0x1ffffffL
        for (i in 0 until 25) {
            remainder *= 10
            val digit = decimal.getOrNull(i)?.digitToInt() ?: 0
            val threshold = (remainder ushr 25).toInt()
            if (digit != threshold) return digit > threshold
            remainder = remainder and 0x1ffffffL
        }
        return decimal.length > 25 || (lower and 1) != 0
    }

    var lo = 0
    var hi = 0x7c00
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (aboveMidpoint(mid)) lo = mid + 1 else hi = mid
    }
    return lo.toLong()
}

/** Round directly at the destination precision, including the subnormal range. */
private fun hexFloat(text: String, fraction: Int, bias: Int): Long {
    val parts = text.split('P', 'p', limit = 2)
    val mantissa = parts[0]
    val exponent = parts.getOrNull(1)?.let {
        val magnitude = it.unsigned().digits(10).toIntOrNull() ?: Int.MAX_VALUE
        if (it.startsWith('-')) -magnitude else magnitude
    } ?: 0
    val whole = mantissa.substringBefore('.').digits(16)
    val tail = mantissa.substringAfter('.', "").let { if (it.isEmpty()) "" else it.digits(16) }
    val bits = buildString {
        for (digit in whole + tail) append(digit.digitToInt(16).toString(2).padStart(4, '0'))
    }.trimStart('0')
    if (bits.isEmpty()) return 0
    val power = bits.length - 1L + exponent - 4L * tail.length
    if (power > bias) throw WatException("hex float out of range $text")
    if (power < -bias - fraction) return 0
    val precision = fraction + 1 - maxOf(0, 1 - bias - power.toInt())
    var mantissaBits = if (precision == 0) 0 else bits.take(precision).padEnd(precision, '0').toLong(2)
    val halfway = bits.getOrNull(precision) == '1'
    if (halfway && ((mantissaBits and 1L) != 0L || bits.indexOf('1', precision + 1) >= 0)) mantissaBits++
    // Include the leading one in the significand so rounding can carry into the exponent.
    return (maxOf(0L, power + bias - 1) shl fraction) + mantissaBits
}

private fun scalarWidth(type: String?): Int = when (type) {
    "i8" -> 8
    "i16" -> 16
    "i32", "f32" -> 32
    "i64", "f64" -> 64
    else -> 0
}

internal fun isDataList(type: String?): Boolean = type == "v128" || scalarWidth(type) != 0

internal fun vectorWidth(shape: String): Int = when (shape) {
    "i8x16" -> 8
    "i16x8", "f16x8" -> 16
    "i32x4", "f32x4" -> 32
    "i64x2", "f64x2" -> 64
    else -> throw WatException("invalid v128.const shape $shape")
}

private fun BinaryWriter.writeNumber(text: String, width: Int, floating: Boolean) {
    val bits = if (floating) floatBits(text, width) else integerBits(text, width)
    repeat(width / 8) { writeByte((bits ushr (8 * it)).toInt()) }
}

internal fun BinaryWriter.writeVector(items: List<Sexpr>, start: Int): Int {
    val shape = items[start].expectSymbol()
    val width = vectorWidth(shape)
    val lanes = 128 / width
    if (items.size - start - 1 < lanes) throw WatException("missing lane for $shape")
    for (i in 1..lanes) writeNumber(items[start + i].expectSymbol(), width, shape[0] == 'f')
    return start + lanes + 1
}

internal fun BinaryWriter.writeDataList(list: Sexpr.Node) {
    val type = list.head ?: throw WatException("expected numeric data type")
    val items = list.items
    if (type == "v128") {
        var i = 1
        while (i < items.size) i = writeVector(items, i)
    } else {
        val width = scalarWidth(type)
        if (width == 0) throw WatException("invalid numeric data type $type")
        for (i in 1 until items.size) writeNumber(items[i].expectSymbol(), width, type[0] == 'f')
    }
}
