# kwasm TCK harness

The [Core and WASI results](components/RESULTS.md) cover one revision on
five hosts. The [Core 3.0 report](CORE-3.0.md) details opcode coverage and
semantic checks. Upstream tests are fetched separately.

## Reproduce the pinned run

Check out the [pinned revisions](#pinned-scheduled-conformance-gate) and build
`wast2json` from that WABT checkout. From the kwasm root, stage an empty output
directory and run the following in Bash with the [component prerequisites](components/README.md).
The helpers verify downloaded archives.

```bash
set -euo pipefail
python3 scripts/pinned_wasm.py /path/to/spec/test/core build/spec-core-wg3 --corpus core
./gradlew :samples-wasi-cli:compileProductionExecutableKotlinWasmWasi
python3 scripts/wasi_components.py --tool "$(bash scripts/prepare-wasm-tools.sh)" \
  --testsuite /path/to/wasi-testsuite
inputs=(
  -Pkwasm.wasi.componentsDir="$PWD/build/wasi-components/suite"
  -Pkwasm.tck.wastDir="$PWD/build/spec-core-wg3"
  -Pkwasm.tck.converterExclusions=wg-3.0-core
  -Pkwasm.tck.wasmTools="$(bash scripts/prepare-wasm-tools.sh)"
  -Pkwasm.wabt.wast2json=/path/to/wast2json
  -Pkwasm.wasi.testsuiteDir=/path/to/wasi-testsuite
)
./gradlew :tck:verifyTckExclusions :tck:verifyWast2JsonExclusions \
  :tck:verifyWasiTestsuiteExclusions :tck:jvmTest "${inputs[@]}" \
  -Pkwasm.tck.simdReference="$(bash scripts/prepare-wasmtime-reference.sh)"
python3 scripts/verify-pinned-results.py :tck:jvmTest
```

For a directory containing only the 97 top-level scripts, keep the
`wg-3.0` converter profile. The `wg-3.0-core` profile also includes the
161 scripts from the seven proposal subdirectories in the pinned suite.

The WABT issue list is specific to the pinned corpus. Without an
explicit baseline, every discovered script must be accepted by the configured
converter.

Reuse the same inputs for Native. Select the tasks that can run on your host.

```bash
# Apple silicon with an installed iOS simulator
tasks=(:tck:macosArm64Test :tck:iosSimulatorArm64Test)
# On Linux x86-64 use tasks=(:tck:linuxX64Test)
./gradlew "${tasks[@]}" "${inputs[@]}"
python3 scripts/verify-pinned-results.py "${tasks[@]}"
```

### Transfer snapshots

On Apple silicon with an arm64 iOS simulator, compare eight captures from
two producers and resume each on a third target. Supply both the original
fixture path and the directory containing the other files. Keep this
directory separate from Gradle task outputs.

```bash
set -euo pipefail
out="$PWD/build/snapshot-transfer"
mkdir -p "$out"
./gradlew :tck:jvmTest :tck:macosArm64Test
python3 scripts/verify-snapshot-transfer.py --write "$out/portable.bin" jvmTest macosArm64Test
./gradlew :tck:iosSimulatorArm64Test \
  -Pkwasm.tck.snapshotInput="$out/portable.bin" -Pkwasm.tck.transferInput="$out"
python3 scripts/verify-snapshot-transfer.py --received "$out/portable.bin" iosSimulatorArm64Test
```

The original fixture parks at a host call with a live `i64` from a metered register
loop. Resuming needs its high word. The receiver starts with an empty
register cache and rejects a mismatched host constant and a split pair of
shared globals. It then restores the incoming bytes in the same store,
compares its own capture and verifies the resumed guest's result,
shared state and fuel.
The [Kotlin/WASI command test](../README.md#run-a-kotlin-script-as-a-wasi-command)
also checks that resuming a parked host call produces the expected output once.

### Corpus discovery

The configured JVM and host-runnable Native tests depend on
`:tck:generateWastJson`. The generator recursively
converts every `.wast` file, preserving its relative directory, and writes the
manifests and binary assets below `wasm-tck/build/generated/tck`. Each adapter
discovers every generated `.json` manifest, confines asset reads to that
generated root, runs each script in a fresh `WastRunner`, and reports all
script failures together. The POSIX Native loader canonicalizes every path and
rejects symlinks and special files instead of traversing them.

The corpus is a test input read from disk. It stays out of the library
artifacts. When `kwasm.tck.wastDir` is absent, ordinary builds leave any
previously generated corpus untouched and skip the upstream suite. Only
configured tests depend on conversion. You can run the local harness alone
with the following command.

```shell
./gradlew :tck:jvmTest :tck:macosArm64Test
```

`kwasm.wabt.wast2json` defaults to `wast2json` on `PATH`. It can be an absolute
path when several WABT versions are installed. The generator explicitly
enables the proposals in kwasm's Wasm 3.0 baseline; it does not use
`--enable-all`, which would also opt into unrelated experimental binary
formats. Override the comma-separated switches when testing another WABT or
corpus revision:

```shell
-Pkwasm.wabt.arguments=--enable-memory64,--enable-gc
```

The default explicit proposal switches include `--no-check`, because WABT is
only the text-to-binary converter in this harness. kwasm still decodes and
validates every emitted module, including negative validation assertions.
Override `kwasm.wabt.arguments` to test a different converter policy.

Quoted `assert_malformed` text is checked for well-formed UTF-8 and parsed by
kwasm's WAT composer. Valid syntax fails that assertion even if a later
semantic check would reject the module. Quoted `assert_invalid` modules use
a binary asset so they reach kwasm's validator. Only an invalid module
satisfies this assertion. A local resource limit or a deferred feature fails
the command.

The harness distinguishes an unknown import from a type mismatch and a
linking error from an initialization trap. Trap and exhaustion assertions
check the expected trap kind, including the shortened diagnostics used by
the pinned scripts.

Exclusions live in `src/commonMain/resources/exclusions` and are loaded by
every adapter on each configured corpus run.
Every non-comment exclusion has the strict format
`relative/test.wast[:command-line] https://issue-tracker/.../issues/123`; the
build rejects untracked skips.

The converter issue lists in `src/commonMain/resources/converter-exclusions/`
track scripts the pinned WABT parser cannot consume. `wabt.txt` covers
eight top-level scripts. `wabt-extensions.txt` covers 20 scripts in the
subdirectories. Local runs that
supply `kwasm.tck.converterExclusions` alone skip these scripts and report
the reduced coverage in the conversion summary.

The `wg-3.0-core` profile also uses wasm-tools for `bulk-memory/memory_init.wast`
and `memory64/memory_init64.wast` when configured. The pinned WABT writer omits
the data count section for modules with zero segments. Four negative tests
in these scripts need an explicit zero to reach validation. They still run
with the same assertions. Use both tools for the full pinned profile.

`:tck:verifyWast2JsonExclusions` rejects malformed, duplicate, unsorted, or
missing entries. With a corpus and converter configured, it also invokes the
converter for every listed script and fails if any entry has become
convertible. `:tck:generateWastJson` emits
`build/generated/tck/_conversion-summary.txt` with counts by converter, the
number of skipped scripts and links to the WABT issues.

`WastRunner` itself is common Kotlin and accepts a `TckAssetLoader`, so platform
test adapters decide how generated resources are loaded. The nightly
differential job can adapt `wasm-tools smith`, wasmtime, and the reference
interpreter through `DifferentialEngine`; no external process API leaks into
the common harness.

The differential job uses the runtime's default floating-point mode. The
wasm-smith configuration canonicalizes nondeterministic arithmetic in the
guest. Explicit NaN bits must still survive loads and reinterpretation as
integers. The adapters compare table bounds errors under one name, keeping
in-bounds null slots and signature mismatches separate. A trap during segment
initialization or the start function is distinguished from the same trap inside
an invoked export.

The nightly job also runs the **wasm3 interpreter**
(<https://github.com/wasm3/wasm3>) as a second oracle alongside wasmtime, built
from source under two pinned refs (the stable `v0.5.0` tag and a frozen `main`
commit) for triangulation. Source trees are content-pinned via SHA-256 of the
GitHub archive tarball. wasm3 abstains from `f32`/`f64` invocations because its
CLI prints floats through lossy `%.7g`/`%.15g` formatting; `DifferentialDriver`
excludes abstained engines from divergence detection so they can never be the
sole cause of a finding. Pass `-Pkwasm.fuzz.wasm3=<path>` (and optionally
`-Pkwasm.fuzz.wasm3Secondary=<path>`) to opt in locally.

The nightly job generates two sets of 128 modules by default. Each module
exposes four scalar functions. The original 256-byte generator inputs run
against Wasmtime and both wasm3 builds. The additional 4,096-byte inputs run
against Wasmtime to cover longer bodies and instructions the pinned wasm3
builds cannot compile. Both passes require four calls per module and zero
divergences. The workflow retains checksums, configuration and separate
evidence for the two sets.

The nightly decoder also flips one to three bits in each validated module,
128 times per input by default. This supplements the random byte stream
with inputs that can reach validation. The harness applies the same module
limits as differential execution and never executes the mutated inputs.
To opt in with a local corpus, pass `-Pkwasm.fuzz.moduleMutationsPerInput=128`
with `-Pkwasm.fuzz.corpusDir=...`. The supported range is 0 through 1,024.
The mutation seed is the raw seed XOR the zero-based sorted module index.
An unexpected exception saves the exact input, seed and iteration alongside
the source path and index.

To reproduce the modules locally, use the wasm-tools version pinned in
`.github/workflows/nightly-fuzz.yml` and an empty destination.

```sh
python3 scripts/generate_smith_corpus.py --tool /path/to/wasm-tools \
  --output build/smith --seed kwasm-wasm-smith-v1 --count 128
```

The default pull-request CI remains offline and does not vendor or download an
upstream corpus. A manually configured local run tests exactly the checkout and
`wast2json` executable supplied by the caller. Unsupported proposal
command/value forms still require tracked runtime exclusions or harness support
before their upstream scripts can pass.

## Pinned scheduled conformance gate

`.github/workflows/pinned-conformance.yml` runs weekly and through
`workflow_dispatch`. Its upstream inputs are immutable and verified after
checkout:

- WebAssembly spec tag `wg-3.0` at
  `9d36019973201a19f9c9ebb0f10828b2fe2374aa`
- WABT at `11602da5423eb9c7517311ed01917ea231594170`
- wasm-tools release `1.264.0` with per-platform archive checksums
- wasi-testsuite at `caf3b66fa3457cc17156864d971387a7e9f5933b`

Each build stages the 97 top-level scripts plus 8 bulk-memory, 4 exception,
17 GC, 25 memory64, 41 multi-memory, 59 SIMD and 7 Relaxed SIMD scripts.
WABT converts 228 scripts and wasm-tools converts 30. The workflow
rechecks all 28 WABT parser exclusions, verifies the two zero-count conversions
separately, and checks the manifest count for each directory.

The workflow runs all four corpora on JVM, Linux x64, Linux arm64, macOS arm64
and the arm64 iOS simulator. It checks the following counts separately for
each target with `scripts/verify-pinned-results.py`. A missing summary,
partial run or unexpected exclusion fails the job.

- 65,199 Wasm commands across all 258 generated manifests, first with default
  execution, then with unit instruction costs forcing source-level steps, then
  with deterministic arithmetic NaNs for portable snapshots.
- All 72 pinned C, Rust and AssemblyScript `wasm32-wasip1` fixtures.
- Three [WASI 0.2 entries](components/p2.json) including the Kotlin command and HTTP proxy.
- 48 [WASI 0.3 entries](components/p3.json) including all 44 upstream guests.
  The selected export must match each manifest, including the patch.
- All eight stable 0.3.3 worlds linked using two ABI forms. These are separate
  from execution results. Four further checks vary the order and host profile.

Use `--reports build/conformance` with either verification script to save the
individual JSON reports with the revision and target. Manual workflow runs
also produce [WASI measurements](../benchmarks/wasi-study/README.md).

The stepped run records the instructions reached, including trapping operations.
The pinned scripts reach 493 of 497 execution opcodes. The truncation script
only defines four exports. `RelaxedSimdTest` executes all 20 Relaxed SIMD
opcodes in each mode, including those four. The verifier checks the opcode sets
on every target independently of the official command count.

The JVM additionally replays all 65,199 commands after composing 2,134
text modules with kwasm's WAT helper, including
the implicit module in `inline-module.wast`. Binary modules and assets for
negative assertions still come from the reference converters. The WAT pass uses the same
assertions and exclusions, with a separate count check.

The JVM gate passes `-Pkwasm.tck.simdReference="$(bash scripts/prepare-wasmtime-reference.sh)"`.
Wasmtime 45.0.0 assembles the generated WAT independently. The test compares
results, both ends of memory and bounds traps for all 236 fixed-width opcodes.
The binary and text gates also check 509 malformed SIMD text assertions.

Gradle invokes the simulator through `simctl` and uses `SIMCTL_CHILD_` to
pass the corpus and exclusion paths to the test process. For Linux arm64,
the Linux x64 build runs `:tck:linkDebugTestLinuxArm64` and packages the
executable and generated core corpus together. An arm64 runner then runs
the binary directly against those inputs and the same WASI checkout. This
avoids a dependency on a Linux arm64 Kotlin/Native host compiler.

The pinned run also transfers a small suspended-state fixture. The guest
parks in a host import with a live operand, nested frames, and two references
to the same struct. Each target restores it, resumes and compares the result,
mutable global and remaining fuel with uninterrupted execution. The Apple
runner passes matching macOS and iOS bytes to a JVM test. The Linux arm64
runner checks that the Apple and Linux artifacts agree, then restores the
JVM and Linux x64 bytes. A separate `vector.bin` keeps two live vectors
and a 64 KiB memory page at a fuel stop. Supply the containing directory
with `-Pkwasm.tck.transferInput` on a receiving host. CI compares the actual
bytes in `wasm-tck/build/transfer/<task>` and checks for a successful restore.
Three more files exercise a Relaxed SIMD calculation across a requested pause,
fuel exhaustion and a suspended import. `memory64.bin` carries a live address,
a uniform 4 GiB range and one raw page. The resumed guest reads below and
above 4 GiB. [Two component transfers](src/commonTest/kotlin/io/heapy/kwasm/tck/ComponentTransfer.kt)
preserve a timer's remaining duration and the exact acknowledged prefix of
a partial write. A final Linux x64 job restores all eight files captured on arm64.

For local diagnosis, `scripts/pinned_wasm.py` and `scripts/verify-pinned-results.py`
accept `--corpus scalar`, `--corpus simd` and the default `--corpus core`.
The first two select historical subsets. CI requires the full corpus and all 32
`either` assertions. Each alternative describes an entire result vector.

Each job uploads execution logs and the converter summary. Gradle jobs also
upload per-target XML and HTML reports. The arm64 job checks the test
process output directly.

## Official WASI Preview 1 testsuite

The same module also contains a dependency-free Kotlin adapter for the official
[`wasi-testsuite`](https://github.com/WebAssembly/wasi-testsuite). Use a pinned
checkout of its `prod/testsuite-base` branch, which contains the precompiled
binaries; kwasm neither downloads nor vendors that repository in a
local/default test run:

```shell
git clone --branch prod/testsuite-base \
  https://github.com/WebAssembly/wasi-testsuite.git /path/to/wasi-testsuite
git -C /path/to/wasi-testsuite rev-parse HEAD

./gradlew :tck:jvmTest :tck:macosArm64Test \
  -Pkwasm.wasi.testsuiteDir=/path/to/wasi-testsuite
```

The property may name the checkout root, another build-output root containing
`wasm32-wasip1` directories, or one `wasm32-wasip1` directory directly.
Discovery is recursive but only Preview 1 `.wasm` fixtures run. An optional
same-basename JSON file is parsed using the upstream legacy
`args/root/env/exit_code/stdout/stderr` schema or its `run`/`read`/`wait`
operation equivalent.

Execution, metadata validation, and result reporting are common Kotlin. The JVM
and Native test adapters only discover and read files. Every declared preopen
is copied to a fresh `InMemoryFileSystem`, and every case receives fresh
streams, a fixed clock, deterministic random bytes, a new `Store`, and only the
declared environment. Assertions compare exact stdout, stderr, and unsigned
exit codes. This avoids mutating the upstream checkout and makes repeat runs
independent.

The configured adapter prints an aggregate fixture summary. Before execution
it also rejects every checked-in exclusion that does not match a discovered
case, so removed or renamed upstream fixtures cannot leave stale skips.

When `kwasm.wasi.testsuiteDir` is absent, the configured-corpus test returns
without running external fixtures, so the default build remains offline.
Skips are allowed only in
`src/commonMain/resources/wasi-exclusions/preview1.txt`, with one exact fixture
path and one HTTPS issue URL per line:

```text
tests/rust/testsuite/wasm32-wasip1/example.wasm https://github.com/heapy/kwasm/issues/123
```

`:tck:verifyWasiTestsuiteExclusions` rejects malformed paths, missing issue
links, and duplicate entries; the configured corpus adapter rejects stale
entries. Unsupported metadata operations and unlisted runtime failures fail
the corpus run rather than silently skipping a test.
