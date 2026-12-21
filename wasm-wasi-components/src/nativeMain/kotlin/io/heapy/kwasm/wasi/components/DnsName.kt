package io.heapy.kwasm.wasi.components

/** Encode Unicode labels with RFC 3492. The resolver applies its own registration policy. */
internal actual fun asciiDomain(name: String): String? {
    val result = mutableListOf<String>()
    for (label in name.replace('。', '.').replace('．', '.').replace('｡', '.').split('.')) {
        if (label.length !in 1..126 || label.first() == '-' || label.last() == '-') return null
        result += if (label.all { it.code < 128 }) label else punycode(label) ?: return null
    }
    return result.joinToString(".")
}

private fun punycode(label: String): String? {
    val points = mutableListOf<Int>()
    var index = 0
    while (index < label.length) {
        val c = label[index++]
        points += when {
            c.isHighSurrogate() && index < label.length && label[index].isLowSurrogate() ->
                0x10000 + (c.code - 0xd800) * 1024 + (label[index++].code - 0xdc00)
            c.isSurrogate() || c.isWhitespace() || c.isISOControl() -> return null
            else -> c.code
        }
    }
    if (points.size > 63) return null
    val out = StringBuilder("xn--")
    for (cp in points) if (cp < 128) out.append(cp.toChar())
    val basic = out.length - 4
    if (basic != 0) out.append('-')
    var done = basic
    var next = 128
    var delta = 0
    var bias = 72
    val digits = "abcdefghijklmnopqrstuvwxyz0123456789"
    while (done < points.size) {
        val min = points.filter { it >= next }.min()
        delta += (min - next) * (done + 1)
        next = min
        for (cp in points) {
            if (cp < next) delta++
            if (cp != next) continue
            var q = delta
            var k = 36
            while (true) {
                val t = (k - bias).coerceIn(1, 26)
                if (q < t) break
                out.append(digits[t + (q - t) % (36 - t)])
                q = (q - t) / (36 - t)
                k += 36
            }
            out.append(digits[q])
            var d = delta / if (done == basic) 700 else 2
            d += d / (done + 1)
            bias = 0
            while (d > 455) {
                d /= 35
                bias += 36
            }
            bias += 36 * d / (d + 38)
            delta = 0
            done++
        }
        delta++
        next++
    }
    return out.toString()
}
