package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.binary.Module

internal actual fun platformVariants(module: Module): List<CompiledModule> = emptyList()
