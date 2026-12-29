@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.component.Component
import io.heapy.kwasm.component.ComponentLimits
import io.heapy.kwasm.component.WasmFormat
import io.heapy.kwasm.wasi.components.WasiComponents

internal const val ENTRY_OPTION = " [--entry=export]"

internal suspend fun Command.run(): Int = when (WasmFormat.detect(bytes)) {
    WasmFormat.Core -> preview1()
    WasmFormat.Component -> {
        val component = Component.decode(bytes, ComponentLimits(core = limits))
        WasiComponents(config).run(component, entry, store)
    }
}
