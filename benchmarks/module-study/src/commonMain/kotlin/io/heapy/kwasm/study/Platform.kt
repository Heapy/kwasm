package io.heapy.kwasm.study

import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module

internal const val HOT_AFTER = 8

internal expect fun finishPlatform(report: Boolean)

internal expect fun installPlatform(policy: String, name: String, m: Module, s: Store): Boolean
