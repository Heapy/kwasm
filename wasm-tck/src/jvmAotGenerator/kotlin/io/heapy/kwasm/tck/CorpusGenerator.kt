package io.heapy.kwasm.tck

import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.compiler.KotlinGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.ModulePasses
import io.heapy.kwasm.compiler.kotlinSources
import java.io.File

private const val PACKAGE = "io.heapy.kwasm.tck.aot"

internal fun main(args: Array<String>) {
    val root = File(args[0]).canonicalFile
    val output = File(args[1]).apply { mkdirs() }
    val generator = KotlinGenerator(
        promoteGlobals = true, modulePasses = ModulePasses(deadFunctions = false), references = ManagedCalls.Inline,
    )
    val profile = args.getOrNull(2)
    val seen = mutableSetOf<String>()
    val artifacts = sortedMapOf<String, String>()
    val files = mutableSetOf("Corpus.kt")
    var functions = 0

    for (manifest in root.walkTopDown().filter { it.isFile && it.extension == "json" }.sorted()) {
        val proposal = if (profile == "--by-proposal") manifest.relativeTo(root).invariantSeparatorsPath.substringBefore('/')
            else profile
        val features = corpusFeatures(proposal)
        val suite = if (profile == "--by-proposal") root.resolve(checkNotNull(proposal)) else root
        fun File.confined() = canonicalFile.also { require(it.startsWith(suite) && it.isFile) }
        val assets = TckAssetLoader { manifest.resolveSibling(it).confined().readBytes() }
        val script = WastScript.parse(manifest.confined().readText())
        for (module in script.compilerInputs(features, assets)) {
            val compiler = KwasmCompiler(module, generator)
            // An identical binary can be validated under two different feature profiles.
            val key = compiler.id.moduleSha256 + proposal.orEmpty()
            if (!seen.add(key)) continue
            val result = compiler.compileModule()
            if (result.emitted.isEmpty()) continue
            val name = "Guest${artifacts.size}"
            functions += result.emitted.size
            artifacts[key] = name
            for ((filename, source) in result.kotlinSources(PACKAGE, name)) {
                check(files.add(filename))
                output.resolve(filename).writeText(source)
            }
        }
    }
    for (file in output.listFiles().orEmpty()) {
        if (file.extension == "kt" && file.name !in files) check(file.delete())
    }
    output.resolve("Corpus.kt").printWriter().use { out ->
        out.println("package $PACKAGE")
        out.println("import io.heapy.kwasm.CompiledModule")
        out.println("internal fun compiledArtifact(sha: String, proposal: String?): CompiledModule? = when (sha.take(2)) {")
        val groups = artifacts.entries.groupBy { it.key.take(2) }
        for (prefix in groups.keys) out.println("    \"$prefix\" -> part$prefix(sha + proposal.orEmpty())")
        out.println("    else -> null\n}")
        for ((prefix, group) in groups) {
            out.println("private fun part$prefix(sha: String): CompiledModule? = when (sha) {")
            for ((sha, name) in group) out.println("    \"$sha\" -> $name.artifact")
            out.println("    else -> null\n}")
        }
    }
    println("Kotlin AOT generated $functions functions for ${artifacts.size}/${seen.size} distinct modules and profiles")
}
