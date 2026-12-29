# Kotlin/Native compiler plugin

[Measurements and decisions](RESULTS.md) · [Local slot costs](LOCAL-SLOTS.md)

This experiment runs [a Kotlin/Wasm guest](src/wasmWasiMain/kotlin/Cycles.kt)
inside the Kotlin/Native 2.5.0 compiler. The [IR extension](src/jvmMain/kotlin/CycleRegistrar.kt)
indexes local functions with bodies and the distinct statically named calls
between them before Native lowering. It reports recursive groups to the
compiler. Calls through values, virtual target resolution and other libraries
are outside this analysis. The extension leaves the IR unchanged.

One request per compilation crosses the [host interface](../src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/plugin/PluginBatch.kt).
The guest copies an adjacency list from linear memory, builds a graph of Wasm
GC objects and runs Tarjan's algorithm with two explicit stacks. It returns
the smallest index in each recursive component and −1 for other vertices.
The driver checks every output byte against an independent two-pass
[Kosaraju traversal](compiler.py). A separate class loader keeps the
compiler's bundled coroutines classes out of the host. Startup includes
opening the host archive, loading classes and reading the Wasm module.

## Inputs

Use JDK 17, the Kotlin/Native distribution in `~/.konan` and the Gradle wrapper.
Set `--konan` for another installation and `--source` to compile the same
source snapshot from a different checkout. Use a fresh output directory
when changing sources or the compiler.

```bash
dir=benchmarks/compiler-plugin
out="$PWD/build/plugin"
./gradlew -Pkwasm.compilerPluginStudy=true :compiler-plugin-study:stagePlugin \
  :compiler-plugin-study:compileProductionExecutableKotlinWasmWasi
python3 "$dir/compiler.py" "$out" pack
python3 "$dir/compiler.py" "$out" capture
python3 "$dir/compiler.py" "$out" verify
python3 "$dir/compiler.py" "$out" measure --rounds 4 --output "$out/compiler.csv"
```

`core` compiles the binary reader, validator and IR plus annotations to a
library. `wat` compiles the text composer against that library. The compiler
processes run in alternating order within each pair of rounds. Compare plain
compilation, graph extraction and the full plugin. Only the initial capture
writes the graph and labels. Timed compilations verify the counts and
checksums before reporting. Extraction, class loading, decoding, execution
(including linking and cleanup) and reporting are separate spans. The sum
of plugin spans omits compiler startup and service loading. Use the
whole-process comparison for the decision.

For the comparison with an earlier runtime, set `before` to the
[baseline driver](../optimizing/baseline.py) output directory containing
`control`. Set `out` to a new directory. Use the same frozen source
tree, guest and compiler for every arm. The two packs have identical
extension and host adapter classes. The original host takes its runtime
jars from the baseline classpath by exact file name. The measured plugin
host used register variant C with validated stack checks off and the
[counter patch](../optimizing/counters.patch). Build it in a separate
checkout. Use JDK 17 for Gradle and the compiler process.

The study compiled the same sources before and after extending the
indexed read planner. Restore that one [earlier source](inputs/core-source.patch)
in a fresh input directory under the project root. The patch affects the
code being analysed only. The live runtime still includes the write path.

```bash
snapshot=build/plugin-input
test ! -e "$snapshot" || exit 1
mkdir -p "$snapshot/wasm-annotations/src" "$snapshot/wasm-core/src/io/heapy" "$snapshot/wasm-wat"
cp -R wasm-annotations/src/commonMain "$snapshot/wasm-annotations/src/"
cp -R wasm-core/src/io/heapy/kwasm "$snapshot/wasm-core/src/io/heapy/"
cp -R wasm-wat/src "$snapshot/wasm-wat/"
git apply --no-index --directory="$snapshot" "$dir/inputs/core-source.patch"
export KWASM_STUDY_MAX_LOAD=20
pluginArgs=(--source "$PWD/$snapshot" --variants original indexed access)
python3 "$dir/compiler.py" "$out" pack --baseline-libs "$before/control/jvm/lib"
python3 "$dir/compiler.py" "$out" capture --source "$PWD/$snapshot"
python3 "$dir/compiler.py" "$out" audit "${pluginArgs[@]}"
python3 "$dir/compiler.py" "$out" measure "${pluginArgs[@]}" --rounds 8 --output "$out/compiler.csv"
```

`measure` resumes an interrupted series in the same directory. To validate
completed observations without launching a compiler, replace `measure`
with `report` and keep the original cases, rounds and variants. These
checks require the same JDK executable, compiler, host, guest, sources and
launch order, as well as the compiled Core library used by WAT. Only a
contiguous prefix can be resumed. The driver saves the last audited
`out.klib` before timing and checks that every compiler process writes a
fresh library with the same SHA-256, including the plain compiler control.
Reading and hashing happen outside the measured process. Replaying into
an existing CSV requires byte-for-byte agreement.
Run `python3 "$dir/verify_compiler.py"` to recompute the [published
comparisons](RESULTS.md#full-compiler-process) from the process and audit
tables without launching Kotlin/Native.

`audit` rebuilds the IR and verifies the graph and reply against the
capture byte for byte. It checks the full fuel charge and paid entries on
the new runtime. The original VM runs without profiling. The timed arms
reject profile output and use the same source, module and extension digests.
`plugin` is the current VM with optional specialization disabled.

[Cold compiler audits](results/compiler-audit.csv) record each pack's hash
and the work between the start of `analyze` and the reply. The reference
with fixed per-instruction costs counted 6,988,598 units on Core and
954,179 on WAT. All new arms paid those totals. Register and inline
rows only account for their own work. The remainder includes ordinary
dispatch. The experimental store path executed 26,960 and 3,600 times
respectively. These cold invocations include lazy initialization, unlike
the [standalone path profiles](results/access-paths.csv) after one warm-up.
The original host has no compatible profiler, so its work columns are blank.

| Input | Functions | Edges | Recursive functions | Groups | Request | Reply |
|---|---:|---:|---:|---:|---:|---:|
| WAT, training | 397 | 814 | 0 | 0 | 4,852 B | 1,588 B |
| Core, held out | 3,174 | 4,730 | 5 | 2 | 31,624 B | 12,696 B |

The [manifest](inputs/manifest.json) identifies the 121,883-byte guest,
the source sets, both captured graphs and expected labels by SHA-256.
`freeze` archives a new capture under `$out/inputs`. For cross-build replay,
`replay` uses the recorded graph payloads and recomputes labels from scratch.
It checks all three hashes before running benchmarks.
The compiler runs on the JVM. Running each captured input through a
Kotlin/Native host measures the same guest and ABI on a second engine.
Those runs exclude the compiler and IR walk.

## Replay

Follow the [region study build](../optimizing/README.md). Generate the
profile on WAT before opening the held-out Core graph. Use the same guest
file for every policy. Run these commands from the repository root.

```bash
opt=benchmarks/optimizing
python3 "$dir/compiler.py" "$out" replay
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C \
  :optimizing-study:stageJvm :optimizing-study:linkReleaseExecutableMacosArm64
python3 "$opt/profiles.py" "$out/replay/wat" "$out/wat/profiles" --cases plugin
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C -Pkwasm.policyStudy=true \
  -Pkwasm.profileInput="$out/plugin.wasm" \
  -Pkwasm.profileTrace="$out/wat/profiles/jvm/plugin/source.tsv" \
  :optimizing-study:stageJvm :optimizing-study:linkReleaseExecutableMacosArm64
```

Start with the [control](../optimizing/README.md) in `$before`. Chasm uses
the same two Kotlin host functions as kwasm. The [Node adapter](../optimizing/v8.mjs)
checks the order of the imports and every byte in the returned labels.
Each engine receives one graph and returns one reply per invocation.
The Wasm hash alone identifies neither input. Check `graphSha256` and
`labelsSha256` in the timing and coverage tables against the [capture
manifest](inputs/manifest.json). The order analysis rejects mixed inputs.

Set `build` to the [counter-disabled build](../optimizing/README.md#calls-exits-and-reentry)
with the WAT profile above. For `leaf`, also apply [continuation.patch](continuation.patch).
Only JVM runs the class-file backend. Both steady comparisons include
Chasm on the matching host and Node V8.

```bash
export KWASM_STUDY_MAX_LOAD=20
for target in jvm native; do
  policies=(vm indexed access terminal fixed-aot)
  if [[ $target == jvm ]]; then policies+=(fixed-class); fi
  for series in core/steady wat/steady core/phases core/lifetime; do
    name=${series%/*}
    mode=${series#*/}
    proof=("${policies[@]}")
    extra=()
    rounds=4
    if [[ $mode == steady ]]; then
      rounds=8
      extra+=(--v8 "$(command -v node)")
      if [[ $name == core ]]; then
        proof+=(leaf leaf-access)
        extra+=(--variant leaf vm "$leaf" --variant leaf-access access "$leaf")
      fi
    fi
    python3 "$opt/compare.py" "$out/replay/$name" "$before/control" "$out/$series-$target" \
      --hosts "$target" --cases plugin --build "$build" --mode "$mode" --rounds "$rounds" \
      --policies "${policies[@]}" --separate-coverage "${proof[@]}" --contrast indexed access "${extra[@]}"
  done
done
python3 "$opt/compare.py" "$inputs" "$before/control" "$out/exports" \
  --build "$build" --cases kotlin kotlin-echo --rounds 8 --policies vm indexed access \
  --separate-coverage vm indexed access --contrast indexed
```

`inputs` contains the [unchanged WASI module](../module-study/README.md).
Run `phases` to link a new Store using the same decoded module and code.
Run `lifetime` to include decode and bind once and time up to 32 calls.
The compiler itself always starts in a fresh process.

## Where the work went

| Input | Paid after one warm-up | Register | Inlined | `call_ref` |
|---|---:|---:|---:|---:|
| [WAT](results/wat-work.csv) | 953,200 | 142,567 | 73,691 | 7,636 |
| [Core](results/core-work.csv) | 6,987,619 | 1,049,189 | 539,963 | 52,900 |

Both hosts produced the same stepped trace on each input. The first call
paid another 979 instructions on each graph, as recorded in the
[cold compiler audits](results/compiler-audit.csv). Every observed
`call_ref` site had a single target on each run. The guard still has to
check the function and owning instance. The [training profile](results/wat-profiles.csv)
shows 8,628 range checks. [Core](results/core-profiles.csv) spends 10.1%
of its paid work in the hottest analysis loop and 9.6% in collection copies.
Inspect the individual [WAT](results/wat-targets.csv) and [Core](results/core-targets.csv)
callsites before attributing the cost to the two batch imports.

Separate twelve-second host samples on Core show [JVM](results/core-jfr.csv)
time in call preparation (35 of 165 main-thread samples). On
[Native](results/core-sample.csv) the suspendable dispatcher accounts for
17.9% of main-thread samples. Stack slot copies and frame management are
visible across the trace. Sample shares describe those runs only. These
processes do not contribute timing samples to the comparisons.

[Initializing locals](LOCAL-SLOTS.md) removed 93,089 Native objects per
VM invocation and 2,234,256 JVM bytes with either generator. The paired
timings could not resolve a change in elapsed time.

### Array operations

[Separate traces](results/access-paths.csv) agree across JVM and Native.
The read candidate replaced 5,823 calls on WAT and 40,708 on Core.
The additional write candidate replaced 3,599 and 26,959 respectively,
including 15,874 object and 11,085 integer stores on Core. The stores
covered 539,180 units of fuel on Core (7.72%). Each successful write
finishes the callee. The caller has already paid for the call. A failed
guard preserves the arguments and leaves the callee's work unpaid. Normal
dispatch starts at the callee entry, so the failing instruction determines
the trap PC and frames.

The admission test holds a live caller operand below a writer and a nested
guard. Three frames, six local slots and five operand slots suffice. Reducing
any one limit by one traps before the write. A subsequent read checks the
unchanged cell. A second guest thread observes the write on the same turn as
in stepped execution for every quantum from the length of the read through
the cost of the writer. Each first-turn image matches byte for byte and
resumes in a fresh VM without the optimization. Indirect calls exercise
integer truncation, signed zero, NaN payloads and a live caller operand.
A separate two-instance test checks the owner and identity of a foreign
object and a function reference across restore. Both host suites require
actual optimized stores.

### Returning from short calls

The [dispatch experiment](continuation.patch) keeps executing in the
caller if a non-tail call completed in place. It keeps the regular call
checkpoint. A new frame, host import, tail call, installed compiled code
or sampler requires normal dispatch. Both patched and unpatched builds
run the Core and compiler tests with validated stack checks.

Use [additional counters](continuation-observe.patch) on a separate
diagnostic build to count completed direct leaves and actual returns to
the caller by opcode. [Verify](continuation.py) against both hosts'
stepped and tier traces after one warm-up. In each capture directory
put the `profiles.py` output under `profiles` and the `tier_coverage.py`
output for `access` under `paths`. Run the following in a fresh checkout
with the indexed access experiment.

```bash
patch -p1 < benchmarks/compiler-plugin/continuation.patch
patch -p1 < benchmarks/compiler-plugin/continuation-observe.patch
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C -Pkwasm.validatedStackChecks=true \
  :optimizing-study:stageJvm :optimizing-study:linkReleaseExecutableMacosArm64
python3 benchmarks/compiler-plugin/continuation.py "$out" "$out/continuations"
```

[Core](results/continuations.csv) skipped redispatch 298,218 times with
the VM and 304,566 times with indexed access. The corresponding WAT counts
were 41,175 and 41,969. This includes 21,710 and 2,997 `call_ref` returns.
Neither graph exercised `call_indirect`. Results, fuel, per-region work,
call targets, exits and plan cache sizes matched the respective controls.
The timing build applies only the dispatch and counter-muting patches.
