package io.heapy.kwasm.compiler

import kotlin.test.*

class RegionSelectionTest {
    private val digest = "a".repeat(64)
    // The first loop exits at each call. The other two overlap and run for long stretches.
    private val profile = CompilationProfile.parse("""
        kwasm-regions-1 $digest
        r 0/1 Source 0 0 100 100 100 -
        r 1/2 Source 0 0 3 3 50 -
        r 1/2.0 Source 0 0 10 10 80 -
        execution
        r 0/1 Compiled 0 0 100 0 100 1=100
        x 0/1 3 16 70
        x 0/1 4 20 20
        x 0/1 5 13 9
        x 0/1 6 40 1
        r 1/2 Compiled 0 0 1 1 50 6=1
        r 1/2.0 Compiled 0 0 2 2 80 6=2
    """.trimIndent())
    private val rates = RegionRates(10.0, 3.0, 11.0, 12.0, 13.0, 15.0)
    private val frequent = RegionCandidate(CompilationSite(0, listOf(1)), 40, false, rates, 10, 4)
    private val outer = RegionCandidate(CompilationSite(1, listOf(2)), 80, true, rates, 350, 20)
    private val inner = RegionCandidate(CompilationSite(1, listOf(2, 0)), 90, true, rates, 1200, 300)
    private val pool = listOf(frequent, outer, inner)

    @Test
    fun priceEveryExitOnceAndNeverAddOverlappingWork() {
        val first = profile.selectRegions(digest, pool, SelectionPolicy.Frequency, 100, 8)
        assertEquals(listOf(frequent.site), first.sites)
        assertEquals(1000.0 - 300 - 770 - 240 - 117 - 15, first.savedPerCallNs)
        assertEquals(14.0, first.startupNs)
        val closed = profile.selectRegions(digest, pool, SelectionPolicy.Closed, 100, 8)
        assertEquals(listOf(inner.site), closed.sites)
        val short = profile.selectRegions(digest, pool, SelectionPolicy.Savings, 200, 1)
        assertEquals(listOf(outer.site), short.sites)
        assertEquals(127.0, short.savingsNs(1))
        val repeated = profile.selectRegions(digest, pool, SelectionPolicy.Savings, 200, 16, dispatchNs = 8.0,
            sharedPrepareNs = 350, sharedBindNs = 3)
        assertEquals(listOf(inner.site), repeated.sites)
        assertEquals(90, repeated.bytes)
        assertEquals(786.0 * 16 - 1853, repeated.savingsNs(16))
        val rebound = profile.selectRegions(digest, pool, SelectionPolicy.Savings, 200, 16, stores = 16)
        assertEquals(listOf(outer.site), rebound.sites)
        assertEquals(670.0, rebound.startupNs)
        assertTrue(profile.selectRegions(digest, pool, SelectionPolicy.Savings, 79, 16).sites.isEmpty())
        assertTrue(profile.selectRegions(digest, pool, SelectionPolicy.Savings, 200, 1, sharedBindNs = 128).sites.isEmpty())
    }

    @Test
    fun compareWithLegacyBackedgesAndRejectForeignOrInvalidCosts() {
        val old = CompilationProfile.parse("kwasm-profile-1 $digest\n1 1 1\n")
        val ordered = profile.selectRegions(digest, pool, SelectionPolicy.Frequency, 200, 1, frequency = old)
        assertEquals(listOf(outer.site), ordered.sites)
        assertFailsWith<IllegalArgumentException> { profile.selectRegions("b".repeat(64), pool, SelectionPolicy.Savings, 40, 8) }
        assertFailsWith<IllegalArgumentException> { profile.selectRegions(digest, pool, SelectionPolicy.Closed, 1, 1, stores = 2) }
        assertFailsWith<IllegalArgumentException> { old.selectRegions(digest, pool, SelectionPolicy.Savings, 100, 1) }
        assertFailsWith<IllegalArgumentException> { rates.copy(entryNs = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { rates.copy(savedPerUnitNs = Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { frequent.copy(bytes = 0) }
    }
}
