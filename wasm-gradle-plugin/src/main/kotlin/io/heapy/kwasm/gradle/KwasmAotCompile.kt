package io.heapy.kwasm.gradle

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.CompilationProfile
import io.heapy.kwasm.compiler.CompilationSite
import io.heapy.kwasm.compiler.KotlinGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.LoopPasses
import io.heapy.kwasm.compiler.ModulePasses
import io.heapy.kwasm.compiler.ProcedureMode
import io.heapy.kwasm.compiler.compileStatic
import io.heapy.kwasm.compiler.kotlinSources
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

@CacheableTask
@ExperimentalKwasmApi
public abstract class KwasmAotCompile : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val guestPath: RegularFileProperty

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val profile: RegularFileProperty

    @get:Input public abstract val generate: Property<Boolean>
    @get:Input public abstract val generatorVersion: Property<String>
    @get:Input public abstract val backend: Property<AotBackend>
    @get:Input public abstract val optimization: Property<Optimization>
    @get:Input public abstract val fallback: Property<Boolean>
    @get:Input public abstract val promoteGlobals: Property<Boolean>
    @get:Input public abstract val canonicalizeNaNs: Property<Boolean>
    @get:Input public abstract val codeBudgetBytes: Property<Int>
    @get:OutputDirectory public abstract val outputDirectory: DirectoryProperty

    @TaskAction
    public fun compile() {
        val module = Module.decode(guestPath.get().asFile.readBytes())
        val files = if (fallback.get()) mixedSources(module) else {
            if (optimization.get() == Optimization.LINKED) {
                throw GradleException("kwasm linked regions require VM fallback")
            }
            val result = module.compileStatic(codeBudgetBytes.get())
            if (result.uncovered.isNotEmpty()) {
                throw GradleException("kwasm AOT requires fallback for " + result.uncovered.joinToString())
            }
            logger.lifecycle("kwasm static AOT ${module.functions.size} local functions, no VM paths")
            result.sources
        }
        val out = outputDirectory.get().asFile
        out.mkdirs()
        val part = Regex("(?:_KwasmAot_|KwasmAot)[0-9]+\\.kt")
        for (file in out.listFiles().orEmpty()) {
            if (file.name.matches(part) && file.name !in files) check(file.delete())
        }
        for ((file, content) in files) out.resolve(file).writeText(content)
    }

    private fun mixedSources(module: Module): Map<String, String> {
        val mode = optimization.get()
        val linked = mode == Optimization.LINKED
        val passes = if (mode == Optimization.BASELINE) LoopPasses.None else LoopPasses()
        val modulePasses = when (mode) {
            Optimization.MODULE -> ModulePasses()
            Optimization.CLOSED_LOOPS -> ModulePasses(loopsOnly = true)
            else -> ModulePasses.None
        }
        val generator = when (backend.get()) {
            AotBackend.KOTLIN -> KotlinGenerator(
                passes, canonicalizeNaNs.get(), promoteGlobals = promoteGlobals.get(), modulePasses = modulePasses,
                references = if (linked) ManagedCalls.Inline else null,
                procedures = if (linked) ProcedureMode.Shared else ProcedureMode.Dispatch,
            )
        }
        val input = profile.orNull?.asFile?.let {
            CompilationProfile.parse(it.readText(), if (linked) module else null)
        }
        val compiler = KwasmCompiler(module, generator)
        val result = if (linked) compiler.compileModule(input, codeBudgetBytes.get(), linkedSites(input))
        else compiler.compileModule(input, codeBudgetBytes.get())
        if (result.ignoredProfile) logger.warn("kwasm AOT ignored a profile for a different guest SHA-256")
        val unit = if (linked) "selected regions" else "local functions"
        logger.lifecycle("kwasm AOT ${result.emitted.size}/${result.regions.size} $unit, refusals ${result.refusals}")
        return result.kotlinSources()
    }

    /** In this mode the host has already chosen the boundaries. Never widen a missing selection. */
    private fun linkedSites(input: CompilationProfile?): List<CompilationSite> {
        val roots = input?.source?.regions.orEmpty().map { it.region }.toSet()
        if (roots.isEmpty()) throw GradleException("kwasm LINKED requires a nonempty region profile")
        return roots.map { root ->
            if (root.path.indices.any { root.copy(path = root.path.subList(0, it)) in roots }) {
                throw GradleException("kwasm LINKED profile contains overlapping regions at $root")
            }
            CompilationSite(root.function, root.path)
        }
    }
}
