package io.heapy.kwasm

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator

internal fun validatedModule(configure: ModuleBuilder.() -> Unit): Module =
    unvalidatedModule(configure).also(ModuleValidator::validate)

// Synthetic modules share a header. Decode real bytes when testing module identity.
internal fun unvalidatedModule(configure: ModuleBuilder.() -> Unit): Module =
    ModuleBuilder().apply(configure).build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
