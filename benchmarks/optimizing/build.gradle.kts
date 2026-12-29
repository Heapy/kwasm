import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins { alias(libs.plugins.kotlin.multiplatform) }

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("io.heapy.kwasm.ExperimentalKwasmApi")
        optIn.add("io.heapy.kwasm.InternalKwasmApi")
    }
    val host = jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    val generator = host.compilations.create("generator") {
        defaultSourceSet.dependencies {
            implementation(project(":compiler"))
            implementation(project(":test-support-wat"))
        }
    }
    val rawInput = providers.gradleProperty("kwasm.optimizingInput").orNull
    val rawTrace = providers.gradleProperty("kwasm.optimizingTrace").orNull
    require((rawInput == null) == (rawTrace == null)) { "supply both optimizingInput and optimizingTrace" }
    val input = rawInput?.let { rootProject.file(it) }
    val trace = rawTrace?.let { rootProject.file(it) }
    val edgeInput = providers.gradleProperty("kwasm.callInput").orNull?.let { rootProject.file(it) }
    val edgeTrace = providers.gradleProperty("kwasm.callTrace").orNull?.let { rootProject.file(it) }
    require((edgeInput == null) == (edgeTrace == null)) { "supply both callInput and callTrace" }
    val otherInput = providers.gradleProperty("kwasm.layoutInput").orNull?.let { rootProject.file(it) }
    val otherTrace = providers.gradleProperty("kwasm.layoutTrace").orNull?.let { rootProject.file(it) }
    require((otherInput == null) == (otherTrace == null)) { "supply both layoutInput and layoutTrace" }
    val profileInput = providers.gradleProperty("kwasm.profileInput").orNull?.let { rootProject.file(it) }
    val profileTrace = providers.gradleProperty("kwasm.profileTrace").orNull?.let { rootProject.file(it) }
    require((profileInput == null) == (profileTrace == null)) { "supply both profileInput and profileTrace" }
    val fixture = rootProject.file("wasm-compiler/src/jvmFixtureGenerator/string-views.wat")
    val allocationProbe = layout.projectDirectory.file("allocation.wat")
    val recursion = providers.gradleProperty("kwasm.recursiveInput").orNull?.let { rootProject.file(it) }
    val policy = providers.gradleProperty("kwasm.policyStudy").orNull.toBoolean()
    val enclosing = providers.gradleProperty("kwasm.enclosingStudy").orNull.toBoolean()
    require(!enclosing || input != null) { "enclosingStudy requires optimizingInput and optimizingTrace" }
    val generated = layout.buildDirectory.dir("generated/kwasm")
    val generateRegions = tasks.register<JavaExec>("generateRegions") {
        inputs.files(listOfNotNull(input, trace, fixture, allocationProbe, edgeInput, edgeTrace, otherInput, otherTrace,
            profileInput, profileTrace, recursion)).withPathSensitivity(PathSensitivity.NAME_ONLY)
        inputs.property("policy", policy)
        inputs.property("enclosing", enclosing)
        if (policy) inputs.files(listOfNotNull(trace, edgeTrace, otherTrace, profileTrace).map { it.resolveSibling("tier.tsv") })
            .withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.dir(generated)
        classpath(generator.output.allOutputs, generator.runtimeDependencyFiles)
        mainClass.set("io.heapy.kwasm.optimizing.GenerateKt")
        args(generated.get().asFile, fixture, allocationProbe.asFile, policy.toString(), enclosing.toString(),
            recursion?.absolutePath ?: "-")
        if (input != null && trace != null) args("typed", input, trace)
        if (edgeInput != null && edgeTrace != null) args("direct", edgeInput, edgeTrace)
        if (otherInput != null && otherTrace != null) args("layout", otherInput, otherTrace)
        if (profileInput != null && profileTrace != null) args("replay", profileInput, profileTrace)
    }
    for (target in listOf(macosArm64(), linuxArm64(), linuxX64())) {
        target.binaries.executable(listOf(NativeBuildType.RELEASE)) {
            entryPoint = "io.heapy.kwasm.optimizing.main"
            baseName = "optimizing-study"
        }
    }
    sourceSets {
        commonMain { kotlin.srcDir(generateRegions) }
        commonMain.dependencies {
            implementation(project(":benchmarks"))
            implementation(project(":compiler"))
            implementation(project(":core"))
            implementation(project(":snapshot"))
            implementation(project(":test-support-wat"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(project(":bindgen-api"))
            implementation(libs.chasm.kmp)
            implementation(libs.kotlinx.io.core)
        }
    }
    val main = host.compilations.getByName("main")
    tasks.register<Sync>("stageJvm") {
        from(main.output.allOutputs) { into("classes") }
        from(main.runtimeDependencyFiles) { into("lib") }
        into(layout.buildDirectory.dir("stage"))
    }
}
