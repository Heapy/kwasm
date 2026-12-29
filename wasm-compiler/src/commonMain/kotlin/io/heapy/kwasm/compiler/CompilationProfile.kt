package io.heapy.kwasm.compiler

import io.heapy.kwasm.FunctionProfile
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.RegionId
import io.heapy.kwasm.RegionProfile
import io.heapy.kwasm.binary.Module

@InternalKwasmApi
public class CompilationProfile private constructor(
    public val moduleSha256: String,
    private val samples: Map<Int, FunctionProfile>,
    public val source: RegionProfile? = null,
    public val execution: RegionProfile? = null,
) {
    private val entries = source?.regions?.associate { it.region to it.entries }

    internal fun weight(site: CompilationSite): Long = when {
        entries != null -> entries[RegionId(site.function, site.path)] ?: 0L
        site.path.isEmpty() -> weight(site.function)
        else -> samples[site.function]?.backedges ?: 0L
    }

    internal fun weight(index: Int): Long {
        if (entries != null) return entries[RegionId(index, emptyList())] ?: 0L
        val sample = samples[index] ?: return 0
        return sample.entries + minOf(Long.MAX_VALUE - sample.entries, sample.backedges)
    }

    public fun encode(): String {
        if (source != null) return encodeRegions(source, execution)
        return buildString {
            appendLine("kwasm-profile-1 $moduleSha256")
            for ((function, sample) in samples) appendLine("$function ${sample.entries} ${sample.backedges}")
        }
    }

    public companion object {
        /** Input observations and optimized visits describe separate runs on the same module. */
        public fun fromRegions(source: RegionProfile, execution: RegionProfile? = null): CompilationProfile {
            validateObservations(source, stepped = true)
            if (execution != null) {
                require(source.moduleSha256 == execution.moduleSha256) { "different profiled modules" }
                validateObservations(execution, stepped = false)
            }
            return CompilationProfile(source.moduleSha256, emptyMap(), source, execution)
        }

        public fun parse(text: String, module: Module? = null): CompilationProfile {
            require(text.length <= 64 * 1024 * 1024) { "oversized kwasm profile" }
            val lines = text.lineSequence().filter { it.isNotBlank() }.onEach {
                require(it.length <= 16_384) { "oversized kwasm profile record" }
            }.iterator()
            require(lines.hasNext()) { "empty kwasm profile" }
            val header = lines.next().split(' ')
            require(header.size == 2 && header.last().isModuleDigest()) { "invalid kwasm profile header" }
            if (module != null) require(header.last() == module.encodedSha256().toHexString()) { "wrong profiled module" }
            if (header.first() == REGIONS_SCHEMA) {
                val (source, execution) = decodeRegions(header.last(), lines)
                return fromRegions(source, execution)
            }
            require(header.first() == "kwasm-profile-1") { "unsupported kwasm profile schema" }
            val samples = mutableMapOf<Int, FunctionProfile>()
            for (line in lines) {
                val tokens = line.split(' ')
                require(tokens.size == 3) { "expected function index, entries, backedges" }
                val index = tokens[0].toInt()
                val sample = FunctionProfile(tokens[1].toLong(), tokens[2].toLong())
                require(index >= 0 && sample.entries >= 0 && sample.backedges >= 0 && index !in samples) {
                    "invalid profile row for function $index"
                }
                samples[index] = sample
            }
            return CompilationProfile(header.last(), samples)
        }
    }
}
