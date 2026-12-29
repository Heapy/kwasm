import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTargetWithHostTests
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest
import java.io.ByteArrayOutputStream
import javax.inject.Inject

private data class ConverterExclusion(
    val script: String,
    val issueUrl: String,
)

private object ConverterExclusionManifest {
    private val windowsAbsolutePath = Regex("^[A-Za-z]:/")

    fun parse(files: Set<File>): List<ConverterExclusion> {
        val entries = files.flatMap(::parseFile).sortedBy(ConverterExclusion::script)
        val duplicate = entries.zipWithNext().firstOrNull { (a, b) -> a.script == b.script }
        check(duplicate == null) { "Duplicate converter exclusion '${duplicate?.first?.script}'" }
        return entries
    }

    private fun parseFile(file: File): List<ConverterExclusion> {
        val entries = file.readLines().mapIndexedNotNull { index, source ->
            val line = source.trim()
            if (line.isEmpty() || line.startsWith("#")) return@mapIndexedNotNull null
            val fields = line.split(Regex("\\s+")).filter(String::isNotEmpty)
            check(fields.size == 2) {
                "${file.path}:${index + 1}: expected '<relative-script.wast> <issue-url>'"
            }
            val script = fields[0]
            check(
                script.endsWith(".wast") &&
                    '\\' !in script &&
                    !script.startsWith("/") &&
                    !windowsAbsolutePath.containsMatchIn(script) &&
                    script.split('/').none { it.isEmpty() || it == "." || it == ".." },
            ) {
                "${file.path}:${index + 1}: converter exclusion must be a confined " +
                    "slash-separated .wast path without a command line"
            }
            val issueUrl = fields[1]
            check(
                issueUrl.startsWith("https://") &&
                    (
                        issueUrl.contains("/issues/") ||
                            issueUrl.contains("/issue/") ||
                            issueUrl.contains("/browse/")
                    ),
            ) {
                "${file.path}:${index + 1}: converter exclusion must carry an HTTPS issue link"
            }
            ConverterExclusion(script, issueUrl)
        }
        check(entries.map(ConverterExclusion::script) == entries.map(ConverterExclusion::script).sorted()) {
            "${file.path}: converter exclusions must be sorted by script path"
        }
        return entries
    }

    fun requirePresent(
        entries: List<ConverterExclusion>,
        inputRoot: File,
    ): Map<String, File> {
        val scripts = inputRoot.walkTopDown()
            .filter { it.isFile && it.extension == "wast" }
            .associateBy { it.relativeTo(inputRoot).invariantSeparatorsPath }
        val stale = entries.filter { it.script !in scripts }
        check(stale.isEmpty()) {
            "Stale converter exclusion(s) do not name scripts in ${inputRoot.absolutePath}: " +
                stale.joinToString { it.script }
        }
        return scripts
    }
}

@CacheableTask
abstract class Wast2JsonTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Input
    abstract val wast2jsonExecutable: Property<String>

    /**
     * Content fingerprint for explicitly supplied converter binaries. The
     * executable string remains supported for PATH lookup, while pinned CI
     * cannot reuse cached JSON produced by older bytes at the same path.
     */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val wast2jsonBinary: RegularFileProperty

    @get:Input
    abstract val wast2jsonArguments: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val converterExclusions: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val wasmToolsBinary: RegularFileProperty

    @get:Input
    abstract val proposal: Property<Boolean>

    @get:Input
    abstract val zeroDataCountScripts: ListProperty<String>

    private val quotedInvalidModule = Regex(
        """\{"type":\s*"assert_invalid"[^\r\n]*"filename":\s*"([^"]+\.wat)"[^\r\n]*}""",
    )

    private val generatedModule = Regex(
        """"type":\s*"module"[^\r\n]*"filename":\s*"([^"]+\.wasm)"""",
    )

    @TaskAction
    fun convert() {
        val outputRoot = outputDirectory.get().asFile
        check(outputRoot.deleteRecursively() || !outputRoot.exists()) {
            "Could not clear stale generated TCK output at ${outputRoot.absolutePath}"
        }
        val exclusions = ConverterExclusionManifest.parse(converterExclusions.files)
        if (!inputDirectory.isPresent) {
            logger.lifecycle(
                "No TCK corpus configured; set -Pkwasm.tck.wastDir=/path/to/spec/test/core " +
                    "to generate wast2json assets.",
            )
            return
        }
        val inputRoot = inputDirectory.get().asFile
        val scripts = ConverterExclusionManifest.requirePresent(exclusions, inputRoot)
        val excludedByScript = exclusions.associateBy(ConverterExclusion::script)
        val zeroCounts = zeroDataCountScripts.get().toSet()
        check(zeroCounts.all { it in scripts && it !in excludedByScript }) {
            "Zero data count scripts must be present and separate from parser exclusions"
        }
        var converted = 0
        var fallback = 0
        var skipped = 0
        scripts.entries
            .sortedBy { it.key }
            .forEach { (relativeScript, script) ->
                val exclusion = excludedByScript[relativeScript]
                if (exclusion != null && !wasmToolsBinary.isPresent) {
                    skipped += 1
                    logger.lifecycle(
                        "WABT converter exclusion: $relativeScript was not converted or executed " +
                            "(${exclusion.issueUrl})",
                    )
                    return@forEach
                }
                val json = outputRoot.resolve(relativeScript.removeSuffix(".wast") + ".json")
                json.parentFile.mkdirs()
                if (proposal.get() || exclusion != null || relativeScript in zeroCounts) {
                    val reason = when {
                        proposal.get() -> "proposal"
                        exclusion != null -> "WABT parser"
                        else -> "zero data count"
                    }
                    logger.lifecycle("Converting $relativeScript with wasm-tools ($reason)")
                    execOperations.exec {
                        executable = wasmToolsBinary.get().asFile.absolutePath
                        args("json-from-wast", script.absolutePath, "-o", json.absolutePath)
                        workingDir = json.parentFile
                    }.assertNormalExitValue()
                    fallback += 1
                    return@forEach
                }
                execOperations.exec {
                    executable = wast2jsonExecutable.get()
                    args(script.absolutePath)
                    args(wast2jsonArguments.get())
                    args("-o", json.absolutePath)
                    workingDir = json.parentFile
                }.assertNormalExitValue()
                reencodeQuotedInvalidModules(json)
                converted += 1
            }
        outputRoot.mkdirs()
        outputRoot.resolve("_conversion-summary.txt").writeText(
            buildString {
                appendLine("WebAssembly spec converter summary")
                appendLine("source scripts: ${scripts.size}")
                appendLine("converted scripts: ${converted + fallback}")
                appendLine("converted by WABT: $converted")
                appendLine("converted by wasm-tools: $fallback")
                appendLine("converter-excluded scripts (not executed): $skipped")
                if (zeroCounts.isNotEmpty()) {
                    appendLine("Zero data count scripts: ${zeroCounts.size}")
                    zeroCounts.sorted().forEach { appendLine("  $it") }
                }
                if (exclusions.isNotEmpty()) appendLine("WABT parser issues:")
                exclusions.forEach { exclusion ->
                    appendLine("  ${exclusion.script} ${exclusion.issueUrl}")
                }
            },
        )
    }

    /**
     * WABT deliberately preserves `(module quote ...)` assets as text. The
     * common runner consumes binaries, so an `assert_invalid` quote must be
     * encoded without validation before the runtime can perform the asserted
     * validation step. Malformed quoted text remains text and is still
     * rejected by the decoder.
     */
    private fun reencodeQuotedInvalidModules(manifestFile: File) {
        var manifest = manifestFile.readText()
        val filenames = quotedInvalidModule.findAll(manifest)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        if (filenames.isEmpty()) return

        val outputRoot = manifestFile.parentFile.canonicalFile
        val arguments = wast2jsonArguments.get().let { configured ->
            if ("--no-check" in configured) configured else configured + "--no-check"
        }
        filenames.forEachIndexed { index, filename ->
            val quotedFile = outputRoot.resolve(filename).canonicalFile
            check(quotedFile.toPath().startsWith(outputRoot.toPath())) {
                "Quoted TCK asset escapes generated output: '$filename'"
            }
            check(quotedFile.isFile) { "Missing quoted TCK asset: ${quotedFile.absolutePath}" }

            val helperDirectory = temporaryDir.resolve(
                "${manifestFile.nameWithoutExtension}-$index",
            ).also { it.mkdirs() }
            val helperManifest = helperDirectory.resolve("quoted.json")
            execOperations.exec {
                executable = wast2jsonExecutable.get()
                args(quotedFile.absolutePath)
                args(arguments)
                args("-o", helperManifest.absolutePath)
                workingDir = helperDirectory
            }.assertNormalExitValue()

            val helperFilename = generatedModule.find(helperManifest.readText())?.groupValues?.get(1)
                ?: error("Quoted invalid module did not produce a binary: ${quotedFile.absolutePath}")
            val helperBinary = helperDirectory.resolve(helperFilename)
            check(helperBinary.isFile) {
                "Quoted invalid module binary is missing: ${helperBinary.absolutePath}"
            }
            val binaryFilename = filename.removeSuffix(".wat") + ".wasm"
            val binaryFile = outputRoot.resolve(binaryFilename).canonicalFile
            check(binaryFile.toPath().startsWith(outputRoot.toPath())) {
                "Encoded TCK asset escapes generated output: '$binaryFilename'"
            }
            binaryFile.parentFile.mkdirs()
            helperBinary.copyTo(binaryFile, overwrite = true)
            manifest = manifest.replace(
                "\"filename\": \"$filename\"",
                "\"filename\": \"$binaryFilename\"",
            )
        }
        manifestFile.writeText(manifest)
    }
}

@CacheableTask
abstract class VerifyWast2JsonExclusionsTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val converterExclusions: ConfigurableFileCollection

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDirectory: DirectoryProperty

    @get:Input
    abstract val wast2jsonExecutable: Property<String>

    @get:Input
    abstract val wast2jsonArguments: ListProperty<String>

    @TaskAction
    fun verify() {
        val entries = ConverterExclusionManifest.parse(converterExclusions.files)
        if (!inputDirectory.isPresent) {
            logger.lifecycle(
                "Verified ${entries.size} converter exclusion(s) for format and uniqueness; " +
                    "configure kwasm.tck.wastDir to verify staleness against a corpus.",
            )
            return
        }

        val inputRoot = inputDirectory.get().asFile
        val scripts = ConverterExclusionManifest.requirePresent(entries, inputRoot)
        entries.forEachIndexed { index, exclusion ->
            val output = temporaryDir.resolve("converter-exclusion-$index.json")
            val capturedStdout = ByteArrayOutputStream()
            val capturedStderr = ByteArrayOutputStream()
            val result = execOperations.exec {
                executable = wast2jsonExecutable.get()
                args(scripts.getValue(exclusion.script).absolutePath)
                args(wast2jsonArguments.get())
                args("-o", output.absolutePath)
                workingDir = temporaryDir
                isIgnoreExitValue = true
                standardOutput = capturedStdout
                errorOutput = capturedStderr
            }
            check(result.exitValue != 0) {
                "Stale converter exclusion '${exclusion.script}': " +
                    "${wast2jsonExecutable.get()} converted it successfully. " +
                    "Remove the exclusion and run the script."
            }
        }
        logger.lifecycle(
            "Verified ${entries.size} converter exclusion(s): every listed script still " +
                "fails conversion with the pinned WABT parser.",
        )
    }
}

@CacheableTask
abstract class VerifyTckExclusionsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val exclusionFiles: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        exclusionFiles.files.sortedBy { it.name }.forEach { file ->
            file.readLines().forEachIndexed { index, source ->
                val line = source.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                val fields = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
                check(fields.size == 2 && fields[0].contains(".wast")) {
                    "${file.path}:${index + 1}: expected '<script.wast>[:line] <issue-url>'"
                }
                check(
                    fields[1].startsWith("https://") &&
                        (
                            fields[1].contains("/issues/") ||
                                fields[1].contains("/issue/") ||
                                fields[1].contains("/browse/")
                        ),
                ) {
                    "${file.path}:${index + 1}: exclusion must carry an HTTPS issue link"
                }
            }
        }
    }
}

@CacheableTask
abstract class VerifyWasiTestsuiteExclusionsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val exclusionFiles: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        exclusionFiles.files.sortedBy { it.name }.forEach { file ->
            val seen = mutableSetOf<String>()
            file.readLines().forEachIndexed { index, source ->
                val line = source.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                val fields = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
                check(fields.size == 2) {
                    "${file.path}:${index + 1}: expected " +
                        "'<relative-fixture.wasm> <issue-url>'"
                }
                val fixture = fields[0].replace('\\', '/')
                check(
                    fixture.endsWith(".wasm") &&
                        !fixture.startsWith("/") &&
                        !Regex("^[A-Za-z]:/").containsMatchIn(fixture) &&
                        fixture.split('/').none { it.isEmpty() || it == "." || it == ".." },
                ) {
                    "${file.path}:${index + 1}: fixture must be a confined relative .wasm path"
                }
                check(seen.add(fixture)) {
                    "${file.path}:${index + 1}: duplicate exclusion '$fixture'"
                }
                check(
                    fields[1].startsWith("https://") &&
                        (
                            fields[1].contains("/issues/") ||
                                fields[1].contains("/issue/") ||
                                fields[1].contains("/browse/")
                        ),
                ) {
                    "${file.path}:${index + 1}: exclusion must carry an HTTPS issue link"
                }
            }
        }
    }
}

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

val configuredProposal = providers.gradleProperty("kwasm.tck.proposal")
val proposalBundle = providers.gradleProperty("kwasm.tck.proposalBundle").orNull.toBoolean()
val suiteDirectory = if (proposalBundle) {
    require(configuredProposal.orNull?.matches(Regex("[a-z][a-z0-9-]*")) == true) {
        "A proposal bundle needs a single kwasm.tck.proposal name"
    }
    configuredProposal.get()
} else "."

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    android {
        namespace = "io.heapy.kwasm.tck"
        compileSdk = 36
        minSdk = 26
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        withHostTest {}
    }
    val host = jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    iosArm64()
    iosSimulatorArm64()
    linuxArm64()
    linuxX64()
    macosArm64()

    sourceSets {
        commonMain {
            dependencies {
                implementation(project(":core"))
                implementation(project(":test-support-wat"))
                implementation(project(":wasi"))
                implementation(project(":wasi-components"))
            }
        }
        commonTest.dependencies {
            implementation(project(":snapshot"))
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmTest.dependencies { implementation(project(":compiler")) }
        jvmMain.dependencies {
            implementation(project(":snapshot"))
            implementation(libs.kotlinx.coroutines.core)
        }
    }

    if (providers.gradleProperty("kwasm.tck.managedRegister").orNull.toBoolean()) {
        require(providers.gradleProperty("kwasm.tck.wastDir").isPresent) { "Register replay needs a configured Core corpus" }
        sourceSets.matching { it.name == "jvmTest" || it.name == "nativeTest" }.configureEach {
            kotlin.srcDir("src/registerTest/kotlin")
            if (name == "nativeTest") dependencies { implementation(project(":compiler")) }
        }
    }

    if (providers.gradleProperty("kwasm.tck.kotlinAot").orNull.toBoolean()) {
        require(providers.gradleProperty("kwasm.tck.wastDir").isPresent) { "Kotlin AOT needs a configured Core corpus" }
        val generator = host.compilations.create("aotGenerator") {
            associateWith(host.compilations.getByName("main"))
            defaultSourceSet.dependencies { implementation(project(":compiler")) }
        }
        val generateCorpus = tasks.register<JavaExec>("generateKotlinCorpus") {
            val input = tasks.named<Wast2JsonTask>("generateWastJson").flatMap { it.outputDirectory }
            val output = layout.buildDirectory.dir("generated/kotlinCorpus")
            inputs.dir(input).withPathSensitivity(PathSensitivity.RELATIVE)
            outputs.dir(output)
            classpath(generator.output.allOutputs, generator.runtimeDependencyFiles)
            mainClass.set("io.heapy.kwasm.tck.CorpusGeneratorKt")
            args(input.get().asFile, output.get().asFile)
            val profile = if (proposalBundle) "--by-proposal" else configuredProposal.orNull
            inputs.property("kwasm.tck.generatorProfile", profile.orEmpty())
            profile?.let { args(it) }
        }
        sourceSets.commonTest { kotlin.srcDir(generateCorpus) }
        sourceSets.matching { it.name == "jvmTest" || it.name == "nativeTest" }.configureEach {
            kotlin.srcDir("src/aotTest/kotlin")
        }
    }
}

// The same per-case timeouts apply under emulation. Keep the ordinary debug test available.
if (providers.gradleProperty("kwasm.tck.hostRelease").orNull.toBoolean()) {
    kotlin.targets.withType<KotlinNativeTargetWithHostTests>().configureEach {
        binaries.test(listOf(NativeBuildType.RELEASE))
        val release = binaries.getTest(NativeBuildType.RELEASE)
        testRuns.named("test") { setExecutionSourceFrom(release) }
    }
}

val wasm3Wast2JsonArguments = listOf(
    "--enable-exceptions",
    "--enable-function-references",
    "--enable-tail-call",
    "--enable-annotations",
    "--enable-code-metadata",
    "--enable-gc",
    "--enable-memory64",
    "--enable-multi-memory",
    "--enable-extended-const",
    "--enable-relaxed-simd",
    // WABT is only the text-to-binary converter here. kwasm performs the
    // validation asserted by the spec corpus, including quoted invalid modules.
    "--no-check",
)
val configuredTckCorpus = providers.gradleProperty("kwasm.tck.wastDir")
val configuredConverterExclusions = providers.gradleProperty("kwasm.tck.converterExclusions")
val configuredWast2Json = providers.gradleProperty("kwasm.wabt.wast2json").orElse("wast2json")
val configuredWast2JsonArguments = providers.gradleProperty("kwasm.wabt.arguments")
    .map { value ->
        value.split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
    }
    .orElse(wasm3Wast2JsonArguments)
val converterManifests = buildList {
    val directory = layout.projectDirectory.dir("src/commonMain/resources/converter-exclusions")
    add(directory.file("wabt.txt"))
    if (configuredConverterExclusions.orNull == "wg-3.0-core" || !configuredTckCorpus.isPresent) {
        add(directory.file("wabt-extensions.txt"))
    }
}

if (configuredProposal.isPresent) {
    require(configuredTckCorpus.isPresent && providers.gradleProperty("kwasm.tck.wasmTools").isPresent) {
        "A proposal corpus needs kwasm.tck.wastDir and kwasm.tck.wasmTools"
    }
    require(!configuredConverterExclusions.isPresent) { "Run proposals separately from the Core corpus" }
}

val generateWastJson = tasks.register<Wast2JsonTask>("generateWastJson") {
    group = "verification"
    description = "Convert a configured WebAssembly spec .wast corpus with WABT wast2json"
    configuredTckCorpus.orNull?.let { corpusPath ->
        inputDirectory.set(rootProject.file(corpusPath))
    }
    outputDirectory.set(layout.buildDirectory.dir("generated/tck"))
    proposal.set(configuredProposal.isPresent)
    wast2jsonExecutable.convention(configuredWast2Json)
    providers.gradleProperty("kwasm.tck.wasmTools").orNull?.let { executable ->
        wasmToolsBinary.set(rootProject.file(executable))
        if (configuredConverterExclusions.orNull == "wg-3.0-core") {
            // WABT 11602da only writes the count for a non-empty data section.
            // These assert_invalid modules need an explicit zero count to reach validation.
            zeroDataCountScripts.set(listOf("bulk-memory/memory_init.wast", "memory64/memory_init64.wast"))
        }
    }
    providers.gradleProperty("kwasm.wabt.wast2json").orNull?.let { executablePath ->
        rootProject.file(executablePath).takeIf(File::isFile)?.let { converterFile ->
            wast2jsonBinary.set(converterFile)
        }
    }
    configuredConverterExclusions.orNull?.let { baseline ->
        check(baseline == "wg-3.0" || baseline == "wg-3.0-core") {
            "kwasm.tck.converterExclusions must be 'wg-3.0' or 'wg-3.0-core'"
        }
        converterExclusions.from(converterManifests)
    }
    // Enable the proposals in kwasm's Wasm 3.0 baseline explicitly. Using
    // --enable-all would also opt into unrelated experimental binary formats
    // such as compact imports and custom page sizes.
    wast2jsonArguments.convention(configuredWast2JsonArguments)
}

val checkedInExclusionFiles = fileTree("src/commonMain/resources/exclusions") {
    include("*.txt")
}
val checkedInWasiExclusionFiles = fileTree("src/commonMain/resources/wasi-exclusions") {
    include("*.txt")
}
val preview1WasiExclusions =
    layout.projectDirectory.file("src/commonMain/resources/wasi-exclusions/preview1.txt")
val configuredWasiTestsuite = providers.gradleProperty("kwasm.wasi.testsuiteDir")
val componentSuite = providers.gradleProperty("kwasm.wasi.componentsDir").orNull?.let { rootProject.file(it) }
val incomingSnapshot = providers.gradleProperty("kwasm.tck.snapshotInput").orNull?.let { rootProject.file(it) }
val transferInput = providers.gradleProperty("kwasm.tck.transferInput").orNull?.let { rootProject.file(it) }
val transferRoot = layout.buildDirectory.dir("transfer")
val simdReference = providers.gradleProperty("kwasm.tck.simdReference").orNull?.let { rootProject.file(it) }
val configuredNativeCorpusTestTasks = setOf(
    "iosSimulatorArm64Test",
    "macosArm64Test",
    "linuxX64Test",
    "linuxArm64Test",
)

tasks.named<Test>("jvmTest") {
    configuredProposal.orNull?.let { systemProperty("kwasm.tck.proposal", it) }
    componentSuite?.let { input ->
        inputs.dir(input).withPropertyName("kwasm.wasi.components").withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("kwasm.wasi.components.dir", input.absolutePath)
    }
    simdReference?.let { runner ->
        inputs.file(runner).withPathSensitivity(PathSensitivity.NONE)
        systemProperty("kwasm.tck.simdReference", runner.absolutePath)
    }
    val output = transferRoot.get().dir(name).asFile
    outputs.dir(output)
    systemProperty("kwasm.tck.transferOutput", output.absolutePath)
    transferInput?.let { input ->
        inputs.dir(input).withPropertyName("kwasm.tck.transferInput").withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("kwasm.tck.transferInput", input.absolutePath)
    }
    incomingSnapshot?.let { snapshot ->
        inputs.file(snapshot).withPropertyName("kwasm.tck.snapshotInput").withPathSensitivity(PathSensitivity.NONE)
        systemProperty("kwasm.tck.snapshotInput", snapshot.absolutePath)
    }
    inputs.property(
        "kwasm.tck.corpusConfigured",
        configuredTckCorpus.map { true }.orElse(false),
    )
    inputs.files(checkedInExclusionFiles)
        .withPropertyName("kwasm.tck.exclusions")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty(
        "kwasm.tck.exclusionsDir",
        layout.projectDirectory.dir("src/commonMain/resources/exclusions").asFile.absolutePath,
    )

    if (configuredTckCorpus.isPresent) {
        // The adapters read files directly. A normal build must not package
        // the corpus or clear a configured test's inputs in another build.
        val generatedDirectory = generateWastJson.flatMap { it.outputDirectory.dir(suiteDirectory) }
        inputs.dir(generatedDirectory)
            .withPropertyName("kwasm.tck.generatedCorpus")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty(
            "kwasm.tck.generatedDir",
            generatedDirectory.get().asFile.absolutePath,
        )
        if (configuredConverterExclusions.isPresent || configuredProposal.isPresent) {
            val sources = rootProject.file(configuredTckCorpus.get()).resolve(suiteDirectory)
            inputs.dir(sources)
                .withPropertyName("kwasm.tck.composerSources")
                .withPathSensitivity(PathSensitivity.RELATIVE)
            systemProperty("kwasm.tck.composerSources", sources.absolutePath)
        }
    }

    inputs.property(
        "kwasm.wasi.testsuiteConfigured",
        configuredWasiTestsuite.map { true }.orElse(false),
    )
    inputs.files(checkedInWasiExclusionFiles)
        .withPropertyName("kwasm.wasi.testsuiteExclusions")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty(
        "kwasm.wasi.testsuite.exclusions",
        preview1WasiExclusions.asFile.absolutePath,
    )
    configuredWasiTestsuite.orNull?.let { configuredPath ->
        val suiteRoot = rootProject.file(configuredPath)
        inputs.dir(suiteRoot)
            .withPropertyName("kwasm.wasi.testsuite")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("kwasm.wasi.testsuite.dir", suiteRoot.absolutePath)
    }
}

private fun KotlinNativeTest.corpusEnvironment(key: String, path: File) {
    // simctl spawn only forwards variables with this prefix to its child.
    val prefix = if (this is KotlinNativeSimulatorTest) "SIMCTL_CHILD_" else ""
    environment(prefix + key, path.absolutePath)
}

tasks.withType<KotlinNativeTest>().configureEach {
    if (name !in configuredNativeCorpusTestTasks) return@configureEach
    configuredProposal.orNull?.let {
        inputs.property("kwasm.tck.proposal", it)
        val prefix = if (this is KotlinNativeSimulatorTest) "SIMCTL_CHILD_" else ""
        environment(prefix + "KWASM_TCK_PROPOSAL", it)
    }
    componentSuite?.let { input ->
        inputs.dir(input).withPropertyName("kwasm.wasi.components").withPathSensitivity(PathSensitivity.RELATIVE)
        corpusEnvironment("KWASM_WASI_COMPONENTS_DIR", input)
    }
    val output = transferRoot.get().dir(name).asFile
    outputs.dir(output)
    corpusEnvironment("KWASM_TCK_TRANSFER_OUTPUT", output)
    transferInput?.let { input ->
        inputs.dir(input).withPropertyName("kwasm.tck.transferInput").withPathSensitivity(PathSensitivity.RELATIVE)
        corpusEnvironment("KWASM_TCK_TRANSFER_INPUT", input)
    }
    incomingSnapshot?.let { snapshot ->
        inputs.file(snapshot).withPropertyName("kwasm.tck.snapshotInput").withPathSensitivity(PathSensitivity.NONE)
        corpusEnvironment("KWASM_TCK_SNAPSHOT_INPUT", snapshot)
    }
    inputs.property(
        "kwasm.tck.corpusConfigured",
        configuredTckCorpus.map { true }.orElse(false),
    )
    if (configuredTckCorpus.isPresent) {
        val generatedDirectory = generateWastJson.flatMap { it.outputDirectory.dir(suiteDirectory) }
        inputs.dir(generatedDirectory)
            .withPropertyName("kwasm.tck.generatedCorpus")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files(checkedInExclusionFiles)
            .withPropertyName("kwasm.tck.exclusions")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        corpusEnvironment("KWASM_TCK_GENERATED_DIR", generatedDirectory.get().asFile)
        corpusEnvironment(
            "KWASM_TCK_EXCLUSIONS_DIR",
            layout.projectDirectory.dir("src/commonMain/resources/exclusions").asFile,
        )
    }

    inputs.property(
        "kwasm.wasi.testsuiteConfigured",
        configuredWasiTestsuite.map { true }.orElse(false),
    )
    inputs.files(checkedInWasiExclusionFiles)
        .withPropertyName("kwasm.wasi.testsuiteExclusions")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    configuredWasiTestsuite.orNull?.let { configuredPath ->
        val suiteRoot = rootProject.file(configuredPath)
        inputs.dir(suiteRoot)
            .withPropertyName("kwasm.wasi.testsuite")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        corpusEnvironment("KWASM_WASI_TESTSUITE_EXCLUSIONS", preview1WasiExclusions.asFile)
        corpusEnvironment("KWASM_WASI_TESTSUITE_DIR", suiteRoot)
    }
}

val verifyTckExclusions = tasks.register<VerifyTckExclusionsTask>("verifyTckExclusions") {
    group = "verification"
    description = "Require every non-comment TCK exclusion to carry an HTTPS issue URL"
    exclusionFiles.from(checkedInExclusionFiles)
}

val verifyWast2JsonExclusions =
    tasks.register<VerifyWast2JsonExclusionsTask>("verifyWast2JsonExclusions") {
        group = "verification"
        description =
            "Reject malformed, missing, or now-convertible whole-script WABT exclusions"
        converterExclusions.from(converterManifests)
        configuredTckCorpus.orNull?.let { corpusPath ->
            inputDirectory.set(rootProject.file(corpusPath))
        }
        wast2jsonExecutable.convention(configuredWast2Json)
        wast2jsonArguments.convention(configuredWast2JsonArguments)
    }

val verifyWasiTestsuiteExclusions =
    tasks.register<VerifyWasiTestsuiteExclusionsTask>("verifyWasiTestsuiteExclusions") {
        group = "verification"
        description = "Require each official WASI fixture exclusion to carry an HTTPS issue URL"
        exclusionFiles.from(checkedInWasiExclusionFiles)
    }

tasks.named("check") {
    dependsOn(verifyTckExclusions)
    dependsOn(verifyWast2JsonExclusions)
    dependsOn(verifyWasiTestsuiteExclusions)
}

val fuzzRawSeed = providers.gradleProperty("kwasm.fuzz.rawSeed").orElse("0x4B5741534D")
val fuzzRawIterations = providers.gradleProperty("kwasm.fuzz.rawIterations").orElse("10000")
val fuzzModuleMutations = providers.gradleProperty("kwasm.fuzz.moduleMutationsPerInput").orElse("0")
val fuzzRawMaximumBytes = providers.gradleProperty("kwasm.fuzz.rawMaxBytes").orElse("4096")
val fuzzSnapshotSeed =
    providers.gradleProperty("kwasm.fuzz.snapshotSeed").orElse("0x534E415053484F54")
val fuzzSnapshotMutationIterations =
    providers.gradleProperty("kwasm.fuzz.snapshotMutationIterations").orElse("1000")
val fuzzSnapshotPropertyIterations =
    providers.gradleProperty("kwasm.fuzz.snapshotPropertyIterations").orElse("16")
val fuzzCorpus = providers.gradleProperty("kwasm.fuzz.corpusDir")
val fuzzRequireDifferential =
    providers.gradleProperty("kwasm.fuzz.requireDifferential").orElse("false")
val fuzzAllowNoCallableExports =
    providers.gradleProperty("kwasm.fuzz.allowNoCallableExports").orElse("false")
val fuzzWasmtime = providers.gradleProperty("kwasm.fuzz.wasmtime").orElse("wasmtime")
val fuzzWasmtimeVersion = providers.gradleProperty("kwasm.fuzz.wasmtimeVersion")
// Optional wasm3 interpreter oracle (github.com/wasm3/wasm3). Unlike
// wasm3Wast2JsonArguments above (WABT flags for the Wasm 3.0 *spec*), these
// properties target the wasm3 *interpreter*. All four are optional: a local
// default run stays offline with no wasm3 binary on PATH.
val fuzzWasm3 = providers.gradleProperty("kwasm.fuzz.wasm3")
val fuzzWasm3Version = providers.gradleProperty("kwasm.fuzz.wasm3Version")
val fuzzWasm3Secondary = providers.gradleProperty("kwasm.fuzz.wasm3Secondary")
val fuzzWasm3SecondaryVersion = providers.gradleProperty("kwasm.fuzz.wasm3SecondaryVersion")
val fuzzArtifacts = providers.gradleProperty("kwasm.fuzz.artifactsDir")
    .map(rootProject::file)
    .orElse(layout.buildDirectory.dir("fuzz-artifacts").map { it.asFile })
val fuzzMaximumModules = providers.gradleProperty("kwasm.fuzz.maxModules").orElse("256")
val fuzzMaximumInvocations =
    providers.gradleProperty("kwasm.fuzz.maxInvocationsPerModule").orElse("4")
val fuzzMaximumModuleBytes =
    providers.gradleProperty("kwasm.fuzz.maxModuleBytes").orElse((1 shl 20).toString())
val fuzzProcessTimeout =
    providers.gradleProperty("kwasm.fuzz.processTimeoutMillis").orElse("5000")
val fuzzExecutionFuel =
    providers.gradleProperty("kwasm.fuzz.executionFuel").orElse("5000000")
val fuzzMaximumRuntimeMemory =
    providers.gradleProperty("kwasm.fuzz.maxRuntimeMemoryBytes").orElse((4L shl 20).toString())
val fuzzMaximumTableElements =
    providers.gradleProperty("kwasm.fuzz.maxTableElements").orElse("1024")
val fuzzMinimizationAttempts =
    providers.gradleProperty("kwasm.fuzz.minimizationAttempts").orElse("32")

val jvmMainCompilation = kotlin.targets.getByName("jvm").compilations.getByName("main")
val nightlyFuzz = tasks.register<JavaExec>("nightlyFuzz") {
    group = "verification"
    description =
        "Run bounded raw, snapshot, and optional wasm-smith/wasmtime differential fuzz gates"
    dependsOn(jvmMainCompilation.compileTaskProvider)
    mainClass.set("io.heapy.kwasm.tck.NightlyFuzzMainKt")
    classpath(jvmMainCompilation.output.allOutputs, jvmMainCompilation.runtimeDependencyFiles)
    jvmArgs("-Xmx768m")

    inputs.property("rawSeed", fuzzRawSeed)
    inputs.property("rawIterations", fuzzRawIterations)
    inputs.property("moduleMutationsPerInput", fuzzModuleMutations)
    inputs.property("rawMaximumBytes", fuzzRawMaximumBytes)
    inputs.property("snapshotSeed", fuzzSnapshotSeed)
    inputs.property("snapshotMutationIterations", fuzzSnapshotMutationIterations)
    inputs.property("snapshotPropertyIterations", fuzzSnapshotPropertyIterations)
    inputs.property("requireDifferential", fuzzRequireDifferential)
    inputs.property("allowNoCallableExports", fuzzAllowNoCallableExports)
    inputs.property("wasmtime", fuzzWasmtime)
    inputs.property(
        "wasmtimeVersion",
        fuzzWasmtimeVersion.map { it }.orElse("<not-pinned-by-caller>"),
    )
    inputs.property(
        "wasm3",
        fuzzWasm3.map { it }.orElse("<not-configured>"),
    )
    inputs.property(
        "wasm3Version",
        fuzzWasm3Version.map { it }.orElse("<not-pinned-by-caller>"),
    )
    inputs.property(
        "wasm3Secondary",
        fuzzWasm3Secondary.map { it }.orElse("<not-configured>"),
    )
    inputs.property(
        "wasm3SecondaryVersion",
        fuzzWasm3SecondaryVersion.map { it }.orElse("<not-pinned-by-caller>"),
    )
    inputs.property("maximumModules", fuzzMaximumModules)
    inputs.property("maximumInvocations", fuzzMaximumInvocations)
    inputs.property("maximumModuleBytes", fuzzMaximumModuleBytes)
    inputs.property("processTimeoutMillis", fuzzProcessTimeout)
    inputs.property("executionFuel", fuzzExecutionFuel)
    inputs.property("maximumRuntimeMemoryBytes", fuzzMaximumRuntimeMemory)
    inputs.property("maximumTableElements", fuzzMaximumTableElements)
    inputs.property("minimizationAttempts", fuzzMinimizationAttempts)
    fuzzCorpus.orNull?.let { corpusPath ->
        inputs.dir(rootProject.file(corpusPath))
            .withPropertyName("wasmSmithCorpus")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    providers.gradleProperty("kwasm.fuzz.wasmtime").orNull?.let { executablePath ->
        rootProject.file(executablePath).takeIf(File::isFile)?.let { executable ->
            inputs.file(executable)
                .withPropertyName("wasmtimeBinary")
                .withPathSensitivity(PathSensitivity.NONE)
        }
    }
    fuzzWasm3.orNull?.let { executablePath ->
        rootProject.file(executablePath).takeIf(File::isFile)?.let { executable ->
            inputs.file(executable)
                .withPropertyName("wasm3Binary")
                .withPathSensitivity(PathSensitivity.NONE)
        }
    }
    fuzzWasm3Secondary.orNull?.let { executablePath ->
        rootProject.file(executablePath).takeIf(File::isFile)?.let { executable ->
            inputs.file(executable)
                .withPropertyName("wasm3SecondaryBinary")
                .withPathSensitivity(PathSensitivity.NONE)
        }
    }
    outputs.dir(fuzzArtifacts)
    // A scheduled fuzz gate must execute even when its deterministic inputs
    // match a prior local run; evidence is a result, not a reusable build cache.
    outputs.upToDateWhen { false }

    val configuredArguments = buildList {
        addAll(listOf("--raw-seed", fuzzRawSeed.get()))
        addAll(listOf("--raw-iterations", fuzzRawIterations.get()))
        addAll(listOf("--module-mutations-per-input", fuzzModuleMutations.get()))
        addAll(listOf("--raw-max-bytes", fuzzRawMaximumBytes.get()))
        addAll(listOf("--snapshot-seed", fuzzSnapshotSeed.get()))
        addAll(
            listOf(
                "--snapshot-mutation-iterations",
                fuzzSnapshotMutationIterations.get(),
            ),
        )
        addAll(
            listOf(
                "--snapshot-property-iterations",
                fuzzSnapshotPropertyIterations.get(),
            ),
        )
        addAll(listOf("--wasmtime", fuzzWasmtime.get()))
        addAll(listOf("--artifacts", fuzzArtifacts.get().absolutePath))
        addAll(listOf("--max-modules", fuzzMaximumModules.get()))
        addAll(
            listOf(
                "--max-invocations-per-module",
                fuzzMaximumInvocations.get(),
            ),
        )
        addAll(listOf("--max-module-bytes", fuzzMaximumModuleBytes.get()))
        addAll(listOf("--process-timeout-ms", fuzzProcessTimeout.get()))
        addAll(listOf("--execution-fuel", fuzzExecutionFuel.get()))
        addAll(
            listOf(
                "--max-runtime-memory-bytes",
                fuzzMaximumRuntimeMemory.get(),
            ),
        )
        addAll(listOf("--max-table-elements", fuzzMaximumTableElements.get()))
        addAll(listOf("--minimization-attempts", fuzzMinimizationAttempts.get()))
        fuzzCorpus.orNull?.let { corpusPath ->
            addAll(listOf("--corpus", rootProject.file(corpusPath).absolutePath))
        }
        fuzzWasmtimeVersion.orNull?.let { version ->
            addAll(listOf("--expected-wasmtime-version", version))
        }
        // wasm3 is an optional oracle; emit its flags only when configured.
        fuzzWasm3.orNull?.let { executable ->
            addAll(listOf("--wasm3", executable))
            fuzzWasm3Version.orNull?.let { version ->
                addAll(listOf("--expected-wasm3-version", version))
            }
        }
        fuzzWasm3Secondary.orNull?.let { executable ->
            addAll(listOf("--wasm3-secondary", executable))
            fuzzWasm3SecondaryVersion.orNull?.let { version ->
                addAll(listOf("--expected-wasm3-secondary-version", version))
            }
        }
        if (fuzzRequireDifferential.get().toBooleanStrict()) {
            add("--require-differential")
        }
        if (fuzzAllowNoCallableExports.get().toBooleanStrict()) {
            add("--allow-no-callable-exports")
        }
    }
    setArgs(configuredArguments)
}
