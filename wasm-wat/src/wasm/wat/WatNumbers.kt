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

internal fun parseNat(text: String): Long {
    val value = text.magnitude()
    if (value > Long.MAX_VALUE.toULong()) throw WatException("natural number out of range $text")
    return value.toLong()
}

internal fun parseIndex(text: String): Int {
    val value = parseNat(text)
    if (value > UInt.MAX_VALUE.toLong()) throw WatException("index out of range $text")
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
    val fraction = if (width == 32) 23 else 52
    val bias = if (width == 32) 127 else 1023
    val infinity = (2L * bias + 1) shl fraction
    when {
        value == "inf" -> return sign or infinity
        value == "nan" -> return sign or infinity or (1L shl (fraction - 1))
        value.startsWith("nan:0x") -> {
            val payload = parseNat(value.substringAfter(':'))
            if (payload !in 1 until (1L shl fraction)) throw WatException("invalid NaN payload $text")
            return sign or infinity or payload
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
        if (width == 32) decimal.toFloatOrNull()?.toRawBits()?.toLong() else decimal.toDoubleOrNull()?.toRawBits()
    } ?: throw WatException("invalid float $text")
    if (bits >= infinity) throw WatException("f$width constant out of range $text")
    return sign or bits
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
