package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.RegionId
import io.heapy.kwasm.RegionStats
import io.heapy.kwasm.RegionTier

@InternalKwasmApi
public enum class SelectionPolicy { Frequency, Closed, Savings }

/** Price a visit using rates calibrated for one generator, host and baseline tier. */
@InternalKwasmApi
public data class RegionRates(
    public val savedPerUnitNs: Double,
    public val entryNs: Double,
    public val directExitNs: Double,
    public val referenceExitNs: Double,
    public val branchExitNs: Double,
    public val otherExitNs: Double,
) {
    init {
        require(savedPerUnitNs.isFinite())
        for (rate in listOf(entryNs, directExitNs, referenceExitNs, branchExitNs, otherExitNs)) {
            require(rate.isFinite() && rate >= 0)
        }
    }

    internal fun saved(row: RegionStats): Double {
        var time = row.paid * savedPerUnitNs - row.entries * entryNs
        for ((at, count) in row.exits) {
            val rate = when (at.opcode) {
                0x10, 0x12 -> directExitNs
                0x11, 0x13, 0x14, 0x15 -> referenceExitNs
                in 0x0c..0x0f -> branchExitNs
                else -> otherExitNs
            }
            time -= count * rate
        }
        return time
    }
}

@InternalKwasmApi
public data class RegionCandidate(
    public val site: CompilationSite,
    public val bytes: Int,
    public val closed: Boolean,
    public val rates: RegionRates,
    public val prepareNs: Long,
    public val bindNs: Long,
) {
    init { require(bytes > 0 && prepareNs >= 0 && bindNs >= 0) }
}

@InternalKwasmApi
public data class RegionSelection(
    public val sites: List<CompilationSite>,
    public val bytes: Int,
    public val savedPerCallNs: Double,
    public val startupNs: Double,
) {
    public fun savingsNs(calls: Long): Double {
        require(calls >= 0)
        return calls * savedPerCallNs - startupNs
    }
}

private data class Price(val candidate: RegionCandidate, val work: Double, val cost: Double, val weight: Long)

private fun CompilationSite.overlaps(other: CompilationSite): Boolean {
    if (function != other.function) return false
    for (i in 0 until minOf(path.size, other.path.size)) if (path[i] != other.path[i]) return false
    return true
}

/**
 * Select from a trial of the supplied regions on the same input. A compiled charge already
 * includes linked callees. Never add stepped work or count an enclosed region a second time.
 * Preparation is shared across stores. Binding is paid once per store.
 */
@InternalKwasmApi
public fun CompilationProfile.selectRegions(
    moduleSha256: String, candidates: List<RegionCandidate>, policy: SelectionPolicy, budgetBytes: Int,
    calls: Long, stores: Long = 1, frequency: CompilationProfile = this,
    dispatchNs: Double = 0.0, sharedPrepareNs: Long = 0, sharedBindNs: Long = 0,
): RegionSelection {
    require(moduleSha256 == this.moduleSha256 && frequency.moduleSha256 == moduleSha256)
    require(budgetBytes >= 0 && stores in 1..calls && dispatchNs.isFinite() && dispatchNs >= 0)
    require(sharedPrepareNs >= 0 && sharedBindNs >= 0)
    val measurements = requireNotNull(execution) { "a separate compiled trial is required" }
        .regions.filter { it.tier == RegionTier.Compiled }.associateBy { it.region }
    val priced = candidates.mapNotNull { item ->
        val site = item.site
        if (item.bytes > budgetBytes || policy == SelectionPolicy.Closed && !item.closed) return@mapNotNull null
        val row = measurements[RegionId(site.function, site.path)]
        val weight = frequency.weight(site)
        val work = row?.let(item.rates::saved) ?: 0.0
        val cost = item.prepareNs.toDouble() + stores.toDouble() * item.bindNs
        when (policy) {
            SelectionPolicy.Savings -> if (work * calls <= cost) return@mapNotNull null
            else -> if (weight == 0L) return@mapNotNull null
        }
        Price(item, work, cost, weight)
    }
    val order = when (policy) {
        SelectionPolicy.Savings -> priced.sortedByDescending { (it.work * calls - it.cost) / it.candidate.bytes }
        else -> priced.sortedByDescending { it.weight }
    }
    val sites = mutableListOf<CompilationSite>()
    var bytes = 0
    var steady = -dispatchNs
    var startup = sharedPrepareNs.toDouble() + stores.toDouble() * sharedBindNs
    for ((item, work, cost) in order) {
        if (item.bytes > budgetBytes - bytes || sites.any { it.overlaps(item.site) }) continue
        bytes += item.bytes
        sites += item.site
        steady += work
        startup += cost
    }
    if (sites.isEmpty() || policy == SelectionPolicy.Savings && calls * steady <= startup) {
        return RegionSelection(emptyList(), 0, 0.0, 0.0)
    }
    return RegionSelection(sites, bytes, steady, startup)
}
