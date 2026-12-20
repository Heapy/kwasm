package io.heapy.kwasm.snapshot

import io.heapy.kwasm.binary.Module

internal fun SnapshotBinary.decode(
    bytes: ByteArray,
    hooks: SnapshotHooks?,
    limits: SnapshotLimits,
    module: Module? = null,
): DecodedSnapshot = decode(SnapshotSource(bytes), hooks, limits, module = module)
