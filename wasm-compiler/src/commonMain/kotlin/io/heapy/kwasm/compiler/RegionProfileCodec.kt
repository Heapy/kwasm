package io.heapy.kwasm.compiler

import io.heapy.kwasm.GuardFailure
import io.heapy.kwasm.ObservedTarget
import io.heapy.kwasm.RegionCall
import io.heapy.kwasm.RegionId
import io.heapy.kwasm.RegionPoint
import io.heapy.kwasm.RegionProfile
import io.heapy.kwasm.RegionStats
import io.heapy.kwasm.RegionTier

internal const val REGIONS_SCHEMA = "kwasm-regions-1"

internal fun String.isModuleDigest(): Boolean = length == 64 && all { it in "0123456789abcdef" }

private fun RegionId.validate() {
    require(function >= 0 && path.size <= 128) { "invalid region path" }
}

private fun RegionPoint.validate() {
    body.validate()
    require(pc >= 0 && opcode >= -1)
}

private fun Map<*, Long>.total(): Long = values.fold(0L) { total, n ->
    require(n > 0 && n <= Long.MAX_VALUE - total) { "invalid histogram" }
    total + n
}

internal fun validateObservations(profile: RegionProfile, stepped: Boolean) {
    require(profile.moduleSha256.isModuleDigest())
    require(profile.overflowEvents == 0L && profile.overflowPaid == 0L) { "truncated profile" }
    val seen = mutableSetOf<Pair<RegionId, RegionTier>>()
    for (row in profile.regions) {
        row.region.validate()
        require(seen.add(row.region to row.tier)) { "duplicate region" }
        require((row.tier == RegionTier.Source) == stepped) { "mixed measurement modes" }
        require(row.noPlan >= 0 && row.refused >= 0 && row.entries >= 0 && row.completed >= 0 && row.paid >= 0)
        row.exits.keys.forEach { it.validate() }
        val exits = row.exits.total()
        if (stepped) require(row.lengths.isEmpty() && row.noPlan == 0L && row.refused == 0L)
        else {
            require(row.lengths.keys.all { it in 0..63 } && row.lengths.total() == row.entries)
            require(row.completed == row.entries - exits) { "unbalanced region" }
            var lower = 0L
            var upper = 0L
            for ((width, n) in row.lengths) if (width > 0) {
                val lo = 1L shl (width - 1)
                val hi = Long.MAX_VALUE ushr (63 - width)
                require(n <= (Long.MAX_VALUE - lower) / lo)
                lower += n * lo
                upper = if (n > (Long.MAX_VALUE - upper) / hi) Long.MAX_VALUE else upper + n * hi
            }
            require(row.paid in lower..upper) { "charge outside length histogram" }
        }
    }
    val points = mutableSetOf<RegionPoint>()
    for (site in profile.calls) {
        site.point.validate()
        require(points.add(site.point) && site.overflow == 0L) { "duplicate or incomplete call site" }
        for (target in site.targets.keys) {
            require(if (target.function == null) !target.sameInstance else checkNotNull(target.function) >= 0)
        }
        val targets = site.targets.total()
        val misses = site.misses.total()
        require(site.checks >= misses && site.checks - misses <= targets)
        require(site.checks == 0L || !stepped && site.point.opcode == 0x14)
    }
}

private fun RegionId.encode(): String = "$function/" + path.joinToString(".")
private fun RegionPoint.encode(): String = "${body.encode()} $pc $opcode"

private fun <T> Map<T, Long>.counts(key: (T) -> String = { it.toString() }): String =
    if (isEmpty()) "-" else entries.joinToString(",") { "${key(it.key)}=${it.value}" }

private fun StringBuilder.writeRun(run: RegionProfile) {
    for (r in run.regions) {
        appendLine("r ${r.region.encode()} ${r.tier} ${r.noPlan} ${r.refused} ${r.entries} ${r.completed} ${r.paid} ${r.lengths.counts()}")
        for ((point, n) in r.exits) appendLine("x ${point.encode()} $n")
    }
    for (site in run.calls) {
        val targets = site.targets.counts { (if (it.sameInstance) "l" else "f") + (it.function ?: "-") }
        appendLine("c ${site.point.encode()} ${site.checks} ${site.misses.counts()} $targets")
    }
}

internal fun encodeRegions(source: RegionProfile, execution: RegionProfile?): String = buildString {
    appendLine("$REGIONS_SCHEMA ${source.moduleSha256}")
    writeRun(source)
    if (execution != null) {
        appendLine("execution")
        writeRun(execution)
    }
}

private fun String.address(): RegionId {
    val (index, path) = split('/', limit = 2).also { require(it.size == 2) }
    return RegionId(index.toInt(), if (path.isEmpty()) emptyList() else path.split('.').map { it.toInt() })
}

private fun List<String>.point() = RegionPoint(this[1].address(), this[2].toInt(), this[3].toInt())

private fun <T> String.histogram(key: (String) -> T): Map<T, Long> = buildMap {
    if (this@histogram != "-") for (item in this@histogram.split(',')) {
        val (id, value) = item.split('=', limit = 2).also { require(it.size == 2) }
        require(put(key(id), value.toLong()) == null) { "duplicate histogram key" }
    }
}

private class Run {
    val regions = mutableListOf<RegionStats>()
    val calls = mutableListOf<RegionCall>()
    private var exits: MutableMap<RegionPoint, Long>? = null

    fun add(fields: List<String>) {
        when (fields.first()) {
            "r" -> {
                require(fields.size == 9)
                val points = mutableMapOf<RegionPoint, Long>()
                exits = points
                regions += RegionStats(
                    fields[1].address(), RegionTier.valueOf(fields[2]), fields[3].toLong(), fields[4].toLong(),
                    fields[5].toLong(), fields[6].toLong(), fields[7].toLong(), points, fields[8].histogram { it.toInt() },
                )
            }
            "x" -> {
                require(fields.size == 5)
                require(requireNotNull(exits).put(fields.point(), fields[4].toLong()) == null) { "duplicate exit" }
            }
            "c" -> {
                require(fields.size == 7)
                exits = null
                val targets = fields[6].histogram {
                    require(it.startsWith('l') || it.startsWith('f'))
                    ObservedTarget(if (it == "f-") null else it.substring(1).toInt(), it[0] == 'l')
                }
                calls += RegionCall(fields.point(), targets, 0, fields[4].toLong(), fields[5].histogram(GuardFailure::valueOf))
            }
            else -> throw IllegalArgumentException("unknown region record")
        }
    }

    fun profile(digest: String) = RegionProfile(digest, regions, calls, 0, 0)
}

internal fun decodeRegions(digest: String, lines: Iterator<String>): Pair<RegionProfile, RegionProfile?> {
    val source = Run()
    var execution: Run? = null
    var rows = 0
    for (line in lines) {
        require(++rows <= 1_000_000) { "oversized kwasm profile" }
        if (line == "execution") {
            require(execution == null)
            execution = Run()
        } else (execution ?: source).add(line.split(' '))
    }
    return source.profile(digest) to execution?.profile(digest)
}
