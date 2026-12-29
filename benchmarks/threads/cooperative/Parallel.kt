package io.heapy.kwasm.benchmarks.threads

import io.heapy.kwasm.binary.Module

internal suspend fun Trial.parallel(module: Module): Result =
    error("build the isolated trial runtime to run the parallel experiment")
