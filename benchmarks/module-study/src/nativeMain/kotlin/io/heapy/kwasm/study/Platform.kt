package io.heapy.kwasm.study

import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module

internal actual fun installPlatform(policy: String, name: String, m: Module, s: Store): Boolean =
    installNative(policy, name, m, s)
