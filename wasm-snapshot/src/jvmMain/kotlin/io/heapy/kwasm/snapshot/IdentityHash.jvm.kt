package io.heapy.kwasm.snapshot

internal actual fun hostIdentityHash(value: Any): Int = System.identityHashCode(value)
