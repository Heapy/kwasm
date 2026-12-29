package io.heapy.kwasm.gradle

import io.heapy.kwasm.ExperimentalKwasmApi
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import javax.inject.Inject

@ExperimentalKwasmApi
public enum class AotBackend { KOTLIN }

@ExperimentalKwasmApi
public enum class Optimization { BASELINE, SPEED, MODULE, CLOSED_LOOPS, LINKED }

@ExperimentalKwasmApi
public open class AotOptions @Inject constructor(objects: ObjectFactory) {
    public val enabled: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    public val backend: Property<AotBackend> = objects.property(AotBackend::class.java).convention(AotBackend.KOTLIN)
    public val optimization: Property<Optimization> = objects.property(Optimization::class.java).convention(Optimization.SPEED)
    public val fallback: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    public val promoteGlobals: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    public val canonicalizeNaNs: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    public val profile: RegularFileProperty = objects.fileProperty()
    public val codeBudgetBytes: Property<Int> = objects.property(Int::class.java).convention(Int.MAX_VALUE)
}
