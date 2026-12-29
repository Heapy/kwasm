package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi

/** Compile [sources] against [classes], and package both outputs. Neither ASM nor the compiler is needed to load them. */
@InternalKwasmApi
public class JvmArtifact internal constructor(
    public val sources: Map<String, String>,
    public val classes: Map<String, ByteArray>,
)

@InternalKwasmApi
public fun ModuleCompilation<JvmRegion>.jvmArtifact(
    packageName: String = "io.heapy.kwasm.generated",
    objectName: String = "KwasmJvm",
): JvmArtifact {
    require(id.spec.backend == "jvm-class" && id.spec.target == "jvm17")
    val sources = registrySources(packageName, objectName) {
        RegistryEntry(it.layout, "run${it.layout.function}_${it.layout.root}", "${it.binaryName}()")
    }
    return JvmArtifact(sources, emitted.associate { it.binaryName.replace('.', '/') + ".class" to it.bytes })
}
