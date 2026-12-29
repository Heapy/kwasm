package io.heapy.kwasm.optimizing

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.CompilationSite

internal actual fun bytecode(module: Module, sites: List<CompilationSite>): CompiledModule =
    error("JVM bytecode requires the JVM host")
