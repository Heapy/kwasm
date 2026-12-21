# WASI verification

Revision [`77750dc`](https://github.com/Heapy/kwasm/commit/77750dc5f56e77b4ea1cf090b5ccfb0e4425fafb) passed [pinned conformance](https://github.com/Heapy/kwasm/actions/runs/50799947042)
and [CI](https://github.com/Heapy/kwasm/actions/runs/50799958748). [Reproduce the full run](../README.md#reproduce-the-pinned-run)
or [run the component guests](README.md) separately.

## Results

Each host ran 258 Core scripts in three modes. Across five hosts that
amounts to 977,985 commands. WASI counts Preview 1 fixtures and the
selected component entry points per host. All five hosts reported zero
failures, exclusions and skipped guests.

| Host and CI job | Core | Stepped | Canonical NaNs | Preview 1 | 0.2 | 0.3 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [JVM 17 on Linux x64](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156772833288) | 65,199 | 65,199 | 65,199 | 72 | 3 | 48 |
| [Linux x64](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156772833288) | 65,199 | 65,199 | 65,199 | 72 | 3 | 48 |
| [Linux arm64](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156784710840) | 65,199 | 65,199 | 65,199 | 72 | 3 | 48 |
| [macOS arm64](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156772833509) | 65,199 | 65,199 | 65,199 | 72 | 3 | 48 |
| [iOS arm64 simulator](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156772833509) | 65,199 | 65,199 | 65,199 | 72 | 3 | 48 |

The [Core checks](../../scripts/verify-pinned-results.py) reached 493 opcodes
in the stepped corpus and four more in targeted tests on each host. JVM
also passed 65,199 commands with 2,134 modules composed from WAT and
10,450 fixed-width SIMD comparisons with Wasmtime 45.0.0.

The following counts are additional tests from the regular CI jobs.

| Test target | `:component` | `:wasi-components` |
| --- | ---: | ---: |
| [JVM 17](https://github.com/Heapy/kwasm/actions/runs/50799958748/job/156771511960) | 34 | 32 |
| [Linux x64](https://github.com/Heapy/kwasm/actions/runs/50799958748/job/156773341870) | 34 | 30 |
| [macOS arm64](https://github.com/Heapy/kwasm/actions/runs/50799958748/job/156773341780) | 34 | 30 |
| [iOS arm64 simulator](https://github.com/Heapy/kwasm/actions/runs/50799958748/job/156773341780) | 34 | 30 |
| [Android host on JDK 17](https://github.com/Heapy/kwasm/actions/runs/50799958748/job/156773341829) | 34 | 29 |

CI compiled Android API 26+ and iOS device targets. No tests ran on an
Android emulator or a physical mobile device. CI also checked the
[four Kotlin/Wasm builds](https://github.com/Heapy/kwasm/actions/runs/50799958748/job/156771511349) with Kotlin 2.5.0 and 2.4.21
and both exception encodings.

## Component coverage

- [0.2](p2.json) covers a standalone command, Kotlin 2.5.0 with the 0.2.12
  command adapter and the Kotlin HTTP proxy at WASI 0.2.9. The same Kotlin sum program
  produced `sum = 42` through Preview 1 and the adapter.
- [0.3](p3.json) includes 44 upstream guests with mixed-version contracts.
  The runner selected 41 commands and three handlers at 0.3.0. It also ran
  three commands and a middleware handler at 0.3.3. An older `run` export
  cannot substitute for the requested entry.
- Each host passed four execution-order and provider combinations, including
  disabled 0.3 bindings and a [dual-command guest](two-runs.wat). Each also
  linked all eight stable 0.3.3 worlds with synchronous and callback adapters.
  These 16 link checks per host are separate from guest execution.
- [Wasmtime 49.0.1](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156771243882) passed 50 guest cases and 11 ABI
  checks, including expected traps. Its CLI cannot supply the next handler
  for [middleware](worlds/middleware.wat). kwasm exercises that path with an
  explicit downstream handler.

The [coverage table](../../wasm-wasi-components/README.md#version-and-world-coverage)
lists 102 of 177 function signatures at 0.2.12 and all 127 at 0.3.3.
Type matching and these executions do not prove complete specification coverage.

## Transfer

All five hosts produced byte-identical [captures](../README.md#transfer-snapshots).
The JVM resumed the Apple captures. Linux arm64 resumed the Linux x64 captures,
then [Linux x64 restored the return set](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156792896421). The six Core
files match the [earlier report](../CORE-3.0.md#transfer-evidence). The
[component checks](../src/commonTest/kotlin/io/heapy/kwasm/tck/ComponentTransfer.kt)
preserved the remaining timer duration across clock origins and wrote exactly
` world` after an acknowledged `hello`.

A separate [Kotlin Preview 1 test](../../samples/wasi-cli/src/hostTest/kotlin/CommandTransfer.kt)
resumed a JVM capture on Linux x64, macOS arm64 and the iOS simulator.
The command printed `sum = 42` exactly once.

| Component capture | Bytes | SHA-256 |
| --- | ---: | --- |
| `timer.bin` | 66,854 | `c72b1ed4617724b12ececa2ea76659f84f3f39c6c578106e2df19a21ac5fe374` |
| `write.bin` | 66,985 | `7e8b549b4f031bcb1874e3618084fd15117ad51fb4e962a13853b00c0cdfa615` |

## Host costs

See the [measurement protocol](../../benchmarks/wasi-study/README.md).
The Preview 1 test compares [`cfcc427`](https://github.com/Heapy/kwasm/commit/cfcc42763bc9b0c7a807b1fd5d7b77450eed6720) and [`77750dc`](https://github.com/Heapy/kwasm/commit/77750dc5f56e77b4ea1cf090b5ccfb0e4425fafb) with identical guest bytes.
Times and peak RSS are medians across eight fresh processes per mode. Cold includes
process creation, decoding and exit. Warm is time per operation after 64 warmups,
measured in seven batches of 16. Commands reuse a decoded guest and instantiate
per call. HTTP reuses a service. Peak RSS includes the process. Snapshot sizes
come from a separate round trip before the first guest operation.

`Stream` copies 13 bytes to stdout and stderr. The WASI 0.3.0 HTTP guest echoes either 4 KiB
or 262,145 bytes, spanning five chunks in the larger case.

### Linux x64

[Measurement job](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156772833424) · [Process samples](../../benchmarks/wasi-study/77750dc/linuxX64.json)

| Runtime | Workload | Cold ms | Warm ms/op | Cold peak MiB | Warm peak MiB | Snapshot bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| JVM | Kotlin CLI · Preview 1 baseline | 601.20 | 5.581 | 83.8 | 153.2 | 28,991 |
| Native | Kotlin CLI · Preview 1 baseline | 26.13 | 4.008 | 23.9 | 25.3 | 28,991 |
| JVM | Kotlin CLI · Preview 1 | 603.44 | 5.567 | 83.3 | 157.6 | 28,991 |
| Native | Kotlin CLI · Preview 1 | 26.55 | 4.005 | 24.6 | 26.0 | 28,991 |
| JVM | Kotlin CLI · WASI 0.2.12 | 768.63 | 7.617 | 95.5 | 172.2 | 29,954 |
| Native | Kotlin CLI · WASI 0.2.12 | 31.08 | 6.467 | 28.8 | 29.0 | 29,954 |
| JVM | Stream · WASI 0.3.0 | 841.57 | 10.363 | 119.2 | 206.1 | 1,116,069 |
| Native | Stream · WASI 0.3.0 | 60.39 | 10.892 | 54.4 | 61.8 | 1,116,069 |
| JVM | HTTP 4 KiB | 944.46 | 4.706 | 129.2 | 186.9 | 1,116,323 |
| Native | HTTP 4 KiB | 82.92 | 5.839 | 62.0 | 68.3 | 1,116,323 |
| JVM | HTTP 256 KiB + 1 B | 1056.37 | 17.279 | 132.9 | 193.8 | 1,116,323 |
| Native | HTTP 256 KiB + 1 B | 101.34 | 18.888 | 68.8 | 70.6 | 1,116,323 |

### macOS arm64

[Measurement job](https://github.com/Heapy/kwasm/actions/runs/50799947042/job/156772833281) · [Process samples](../../benchmarks/wasi-study/77750dc/macosArm64.json)

| Runtime | Workload | Cold ms | Warm ms/op | Cold peak MiB | Warm peak MiB | Snapshot bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| JVM | Kotlin CLI · Preview 1 baseline | 493.00 | 6.042 | 84.1 | 139.7 | 28,991 |
| Native | Kotlin CLI · Preview 1 baseline | 23.59 | 4.622 | 19.5 | 20.7 | 28,991 |
| JVM | Kotlin CLI · Preview 1 | 505.10 | 5.089 | 87.7 | 141.6 | 28,991 |
| Native | Kotlin CLI · Preview 1 | 26.60 | 4.652 | 19.7 | 21.2 | 28,991 |
| JVM | Kotlin CLI · WASI 0.2.12 | 600.90 | 8.016 | 98.3 | 156.0 | 29,954 |
| Native | Kotlin CLI · WASI 0.2.12 | 38.90 | 7.165 | 22.5 | 23.0 | 29,954 |
| JVM | Stream · WASI 0.3.0 | 603.46 | 9.629 | 126.3 | 248.0 | 1,116,069 |
| Native | Stream · WASI 0.3.0 | 52.81 | 10.232 | 45.3 | 48.8 | 1,116,069 |
| JVM | HTTP 4 KiB | 601.82 | 4.440 | 138.5 | 181.1 | 1,116,323 |
| Native | HTTP 4 KiB | 63.26 | 4.751 | 52.9 | 61.6 | 1,116,323 |
| JVM | HTTP 256 KiB + 1 B | 675.28 | 11.584 | 141.0 | 194.8 | 1,116,323 |
| Native | HTTP 256 KiB + 1 B | 94.12 | 17.789 | 59.1 | 60.9 | 1,116,323 |

### Preview 1 changes

Paired geometric changes relative to the baseline, with approximate 95%
intervals in percent. Each of the eight pairs alternated which build ran
first. Positive values indicate more time or memory. These short runs on
shared hosts describe this guest and hardware.

| Host | Cold time | Warm time | Cold peak RSS | Warm peak RSS |
| --- | ---: | ---: | ---: | ---: |
| Linux x64 JVM | +0.2% [-4.1, +4.6] | +1.1% [-11.8, +15.9] | -3.5% [-12.4, +6.2] | +2.4% [-1.6, +6.6] |
| Linux x64 Native | -1.2% [-8.9, +7.1] | +0.2% [-2.7, +3.2] | +2.8% [+2.5, +3.2] | +3.2% [+2.7, +3.6] |
| macOS arm64 JVM | +2.0% [-13.8, +20.8] | -5.5% [-28.6, +24.9] | +2.2% [-0.4, +4.9] | +1.5% [-1.4, +4.6] |
| macOS arm64 Native | +10.0% [-2.2, +23.7] | -1.7% [-17.5, +17.0] | +1.0% [+1.0, +1.1] | +1.8% [+1.2, +2.5] |

Every timing interval includes zero. For Native on macOS, cold startup
had a +10.0% point estimate with an interval of −2.2% to +23.7%. These
samples cannot rule out a slowdown.

Native peak RSS increased in both modes. The median rose by 0.71 MiB
cold and 0.76 MiB warm on Linux x64, and by 0.20 MiB cold and 0.49 MiB
warm on macOS arm64. The candidate executable includes the component host.
All JVM RSS intervals include zero. The Preview 1 snapshot stayed at
28,991 bytes across both builds, hosts and runtimes.
