# Memory64 storage

The portable runtime keeps a single array through 256 MiB. Above that
threshold it stores sorted ranges of uniform pages and materializes
partially written pages. A lazy cache indexes 1,024 recently accessed raw
pages. See [memory limits](../README.md#store-limits-and-lifecycle) and
[the implementation](../wasm-core/src/wasm/core/PagedMemory.kt).

## Access cost

Apple M4 Max, macOS ARM64, Kotlin 2.5.0 release, Corretto 17.0.21.1
with `-Xbatch`. Times below are ns per aligned i32 read, increment and
write. Each fork checks the sum of all loads. The [driver](tools/memory_study.py)
alternates portable-first and mapped-first in two ABBA blocks. It uses
eight pairs of fresh processes, six warmups and seven measured samples
of 1,048,576 updates per process. Columns show medians of fork means.
The last column is the paired geometric time change with an approximate
95% t interval on log ratios. Lower times are better.

| Host | Pattern | Portable | Mapped | Mapped time change |
| --- | --- | ---: | ---: | ---: |
| JVM | 32 MiB array | 16.27 | 9.15 | −44% [−46, −43] |
| JVM | Two hot pages | 5.55 | 4.13 | −19% [−32, −2] |
| JVM | 512 scattered pages | 18.36 | 9.82 | −46% [−53, −38] |
| Native | 32 MiB array | 10.20 | 5.40 | −49% [−56, −40] |
| Native | Two hot pages | 24.49 | 4.64 | −82% [−86, −78] |
| Native | 512 scattered pages | 54.74 | 6.29 | −89% [−91, −87] |

The small control increments the first word of each 64 KiB page.
The other patterns reserve 4 GiB plus two pages and alternate between
addresses around 2 and 4 GiB. Without the lookup cache, an earlier run
of the same portable probe took 10.42 and 41.03 ns on JVM, 48.27 and
140.03 ns on Native. Those runs were separate, so the paired intervals
above apply only to portable versus mapped storage.

The JVM prototype uses up to five 1 GiB little-endian buffers mapped
from a temporary file. Native uses one anonymous mapping and typed
32-bit accesses. For the scattered pattern, median process peak RSS was
98.9 versus 62.7 MiB on JVM and 19.7 versus 14.3 MiB on Native.
The two hot pages took 15.1 versus 22.2 ms for first touch on JVM
and 16.4 versus 16.6 µs on Native. First touch includes initialization
and cold method costs. RSS covers the process and depends on OS paging.

## Decision

Keep the common implementation for this revision. It can represent a
multi-GiB fill in one range, grow without reserving the whole address
space, and produce the same bytes across hosts. The 256 MiB cutover is
a storage policy chosen to retain direct register loads and array
borrows for ordinary guests. This experiment does not identify an
optimal cutover.

Native mapping merits further work for dense large memories. The probe
covers aligned access only. It does not implement resizing, cross-buffer
access, host borrows, dirty tracking, snapshot freezing or rollback.
The JVM prototype also needs a file and has no explicit unmap operation.
These results cannot establish an end-to-end speedup in Wasm execution.

```sh
./gradlew :benchmarks:stageRegisterStudyJvm :benchmarks:linkMemoryStudyReleaseExecutableMacosArm64
python3 benchmarks/tools/memory_study.py build/memory-study
```

For a Linux measurement, substitute the matching Native link task and
pass `--target linuxArm64` or `--target linuxX64` on that host.
