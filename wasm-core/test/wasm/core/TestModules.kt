package io.heapy.kwasm

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator

internal fun validatedModule(
    features: ModuleFeatures = ModuleFeatures(),
    configure: ModuleBuilder.() -> Unit,
): Module = unvalidatedModule(features, configure).also { ModuleValidator.validate(it, features = features) }

// Synthetic modules share a header. Decode real bytes when testing module identity.
internal fun unvalidatedModule(
    features: ModuleFeatures = ModuleFeatures(),
    configure: ModuleBuilder.() -> Unit,
): Module = ModuleBuilder(features).apply(configure).build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
