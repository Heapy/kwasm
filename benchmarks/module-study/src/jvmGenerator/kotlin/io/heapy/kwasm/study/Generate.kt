package io.heapy.kwasm.study

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.CompilationProfile
import io.heapy.kwasm.compiler.CompilationSite
import io.heapy.kwasm.compiler.KotlinGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.LoopPasses
import io.heapy.kwasm.compiler.ModulePasses
import io.heapy.kwasm.compiler.kotlinSources
import io.heapy.kwasm.compiler.visitLoops
import java.io.File
import kotlin.time.measureTimedValue

public fun main(args: Array<String>) {
    val inputs = File(args[0])
    val output = File(args[1])
    val names = args[2].split(',').filter { it.isNotBlank() }
    val policies = args[3].split(',').filter { it != "vm" && it != "kernels" }
    val files = mutableMapOf<String, String>()
    val budget = args[4].toInt()
    val jvm = JvmGuests()
    val native = NativeGuests(args[7], policies.toSet())
    val jit = policies.any { it == "jit" || it == "jit-closed" }
    val common = policies.filter { it !in setOf("class", "jit", "jit-closed", "c", "llvm", "clang", "patch") }
    val checks = buildString {
        appendLine("package io.heapy.kwasm.study")
        appendLine("internal val fixtures = mapOf<String, ByteArray>(")
        for (name in names.filter { it == "scalar" || it == "suspend" || it == "relocated" }) {
            val wasm = inputs.resolve("$name.wasm").readBytes()
            appendLine("    \"$name\" to byteArrayOf(${wasm.joinToString()}),")
        }
        appendLine(")")
        require(policies.all { it.matches(Regex("[a-z-]+")) })
        appendLine("internal val policies = listOf<String>(" + policies.joinToString { "\"$it\"" } + ")")
    }
    writeSources(File(args[10]), mapOf("Fixtures.kt" to checks))
    val index = buildString {
        appendLine("package io.heapy.kwasm.study")
        appendLine("import io.heapy.kwasm.Store")
        appendLine("import io.heapy.kwasm.binary.Module")
        appendLine("internal fun install(policy: String, name: String, m: Module, s: Store): Boolean = when (policy + \"/\" + name) {")
        for ((i, name) in names.withIndex()) {
            require(name.matches(Regex("[a-z0-9-]+")))
            if (policies.isEmpty()) continue
            val bytes = inputs.resolve("$name.wasm").readBytes()
            val module = Module.decode(bytes)
            val canonicalizeNaNs = name == "state" || name == "suspend"
            if ("class" in policies) jvm.add(i, name, module, budget, canonicalizeNaNs)
            native.add(i, name, module, budget, canonicalizeNaNs)
            for ((j, policy) in common.withIndex()) {
                val optimization = when (policy) {
                    "module", "trained" -> ModulePasses()
                    "closed", "hot", "inner" -> ModulePasses(loopsOnly = true)
                    "no-inline" -> ModulePasses(inlineLeaves = false)
                    "no-tables" -> ModulePasses(guardedTables = false)
                    "no-imports" -> ModulePasses(guardedImports = false)
                    "no-constants" -> ModulePasses(constants = false)
                    "no-dce" -> ModulePasses(deadFunctions = false)
                    "no-checks" -> ModulePasses(redundantChecks = false)
                    else -> ModulePasses.None
                }
                val passes = when (policy) {
                    "kotlin", "priority", "pgo", "globals", "portable" -> LoopPasses()
                    "baseline" -> LoopPasses.None
                    "no-induction" -> LoopPasses(induction = false)
                    "no-invariants" -> LoopPasses(invariants = false)
                    "no-ranges" -> LoopPasses(ranges = false)
                    else -> {
                        require(optimization != ModulePasses.None) { "unknown policy $policy" }
                        LoopPasses()
                    }
                }
                val registry = "Guest${i}_$j"
                val profile = if (policy in listOf("pgo", "trained", "hot")) {
                    CompilationProfile.parse(inputs.resolve("$name.profile").readText())
                } else null
                val generator = KotlinGenerator(passes,
                    canonicalizeNaNs = canonicalizeNaNs || policy == "portable",
                    promoteGlobals = policy == "globals", modulePasses = optimization)
                val (compiled, elapsed) = measureTimedValue {
                    val compiler = KwasmCompiler(module, generator)
                    val priorities = if (policy == "priority") module.priorities() else null
                    val result = if (priorities != null) {
                        compiler.compileModule(codeBudgetBytes = budget, sites = priorities)
                    } else if (policy == "inner") {
                        compiler.compileModule(profile, budget, module.loopSites())
                    } else compiler.compileModule(profile, budget)
                    check(!result.ignoredProfile) { "wrong profile for $name" }
                    val sources = result.kotlinSources("io.heapy.kwasm.study", registry)
                    files += sources
                    "${result.emitted.size}/${result.regions.size} bytes=${sources.values.sumOf { it.length }} " +
                        "sha256=${result.id.moduleSha256} ${result.refusals}"
                }
                println("GENERATED guest=$name policy=$policy ns=${elapsed.inWholeNanoseconds} regions=$compiled")
                appendLine("    \"$policy/$name\" -> $registry.install(s, m)")
            }
        }
        appendLine("    else -> installPlatform(policy, name, m, s)")
        appendLine("}")
    }
    files["Registry.kt"] = index
    jvm.write(File(args[5]), File(args[6]), jit)
    native.write(File(args[8]), File(args[9]))
    writeSources(output, files)
}

internal fun Module.loopSites(): List<CompilationSite> = buildList {
    visitLoops { fn, path -> if (path != null) add(CompilationSite(fn, path)) }
}

internal fun writeSources(output: File, files: Map<String, String>) {
    output.mkdirs()
    for (file in output.listFiles().orEmpty()) if (file.name !in files) check(file.delete())
    for ((name, source) in files) {
        val file = output.resolve(name)
        if (!file.exists() || file.readText() != source) file.writeText(source)
    }
}
