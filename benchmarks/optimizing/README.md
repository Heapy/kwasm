# Selecting Kotlin/Wasm regions

[Experiment review](REGISTER-CALLS.md) · [Profiles and decision](REGIONS.md) · [Selection](SELECTION.md) · [Plan](../../OPTIMIZING-COMPILER-PLAN.md)

Prepare the [module study inputs](../module-study/README.md) once. Run from
the repository root with JDK 17. Keep builds for timing separate from
`-Pkwasm.validatedStackChecks=true` correctness runs.

```sh
dir=benchmarks/optimizing
inputs=benchmarks/build/module-inputs
out=build/regions
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C \
  -Pkwasm.validatedStackChecks=false :optimizing-study:stageJvm \
  :optimizing-study:linkReleaseExecutableMacosArm64
python3 "$dir/profiles.py" "$inputs" "$out"
python3 "$dir/host_samples.py" "$inputs" "$out/host"
python3 "$dir/tier_coverage.py" "$inputs" "$out" "$out/coverage"
```

`kotlin` runs the linked test suite. `kotlin-echo` uses the same bytes,
registers the generated bindings and round-trips four encoded strings
through the suspendable host adapter. It checks every reply, including
an empty string, ASCII, text with a surrogate pair and a longer CJK input.
These are different exports of one module. Only the suite runs the test
framework. The [small fixture](../../wasm-compiler/src/jvmFixtureGenerator/string-views.wat)
combines typed dispatch with flat and offset arrays of packed characters.

## Counting rules

Use a fresh process for each observation. The default profile measures the
second invocation after linking. Pass `--warmups 0` for first-call counts.
Each TSV records the input SHA-256. A region such as `3/-2.0` starts in
absolute function 3, enters the else arm of instruction 1 (bitwise
complement) and then loop 0. PCs are zero-based within a body. PC −1
marks a constraint on the whole body.

* `source` uses the unit-cost table to execute each instruction separately.
  It charges the innermost active loop or the current function once.
  Entries count visits to the first instruction of a nonempty body.
  A backedge completes one iteration. Branches leaving a loop are exits.
  A call target is recorded after resolution. A failed type check has no
  target. Cross-instance calls retain the relation to the caller, never
  an instance identifier. The compiler runs after execution.
* `tier` uses unit fuel with the regular dispatcher. A selected register
  or compiled region owns all work until completion or publication.
  Refusal precedes entry. A side exit names the first unpaid operation,
  including zero-progress exits. Length bucket zero counts zero work,
  bucket n covers 2^(n−1) through 2^n−1 instructions. Source execution,
  including any other unobserved work, accounts for the remainder. The raw
  log separates inline shortcuts from register programs.
  Never add the source and tier columns together.
* `sample` requests a guest stack every millisecond. Only the owning
  coroutine inspects live frames, at its next dispatch. Inclusive counts
  deduplicate recursion. Parent and child percentages overlap. This is
  a time sample with dispatch bias. An uninterrupted region may finish
  before the owner processes a request. Cross-check host execution with
  the separate JFR and macOS sample recordings from `host_samples.py`.
  Never use profiled processes in throughput comparisons.

`profiles.py` rejects a changed digest, unequal source traces across hosts,
inconsistent results, overflow, unpaid work in the stepped run and excess
tier charges. It retains all rows in the raw logs. Published tables take
the union of the top 20 by self samples and exclusive work plus the string
candidate. Target tables include the top 20 call sites overall and the top
20 `call_ref` sites. Use `--report` to validate and rebuild without rerunning.

## Managed loops

Use the same inputs and a completed source profile from above. The
[generator](src/jvmGenerator/kotlin/io/heapy/kwasm/optimizing/Generate.kt)
validates its digest and fuel balance and ranks visited loops by local
typed calls. Each call belongs to the innermost active loop. The generator
takes the highest-ranked loop accepted by both backends. All six policies
run that one site on both inputs without changing the trace.

```sh
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C \
  -Pkwasm.optimizingInput="$inputs/kotlin.wasm" \
  -Pkwasm.optimizingTrace="$out/jvm/kotlin/source.tsv" \
  -Pkwasm.validatedStackChecks=false :optimizing-study:stageJvm \
  :optimizing-study:linkReleaseExecutableMacosArm64
python3 "$dir/transfer.py" "$out/images"
for policy in reg-dispatch reg-guard reg-inline aot-dispatch aot-guard aot-inline
do
  python3 "$dir/tier_coverage.py" "$inputs" "$out" "$out/managed" \
    --tier Compiled --cases kotlin kotlin-echo --cold-control kotlin-echo --policy "$policy"
done
python3 "$dir/allocations.py" "$inputs" "$out/allocations"
```

After [generating the pinned manifests](../../wasm-tck/README.md#pinned-scheduled-conformance-gate),
run `python3 "$dir/ir_check.py" "$inputs" "$out/ir" --tools "$wasmTools"`
with Kotlin 2.5.0 on PATH. The scan covers valid modules, including link
and start failures. It checks both modes of IR caching on both hosts,
then compares the complete outputs. Each [digest](results/ir.csv) covers
the ordered inputs and all counters and fingerprints for that group.
An isolated loop and its parent can contribute rows for the same instruction.

[Transfer](transfer.py) compares byte images at an unpaid typed call and
a backedge. Each producer runs the compiled loop. Each consumer starts a
new process with an empty VM and checks the result and final fuel. Pass
`--runner linuxX64=/path/to/wrapper` to include additional hosts. A wrapper
forwards its arguments and standard output to the staged executable.

[Allocation probes](allocation.wat) fix the work at 1, 16 and 8192
iterations per invocation. Subtract an empty measurement in the same
process. On JVM count bytes allocated by the calling thread. On Native
count managed objects by subtracting the previous live set from the
sum of swept and surviving objects. Discard samples with intervening GC
epochs and report the loss. Neither measure includes off-heap memory.
For a guest invocation the table uses zero as the iteration marker.
`allocation-processes.csv` records the median of the retained samples in
each process, the lost count and live bytes. A blank median means all
samples were lost. The embedded loop fixture travels in the executable.
For external guests the table includes the Wasm digest and, if applicable,
the graph and expected label digests. Use `--resume` to validate the host
artifacts, commands, inputs and completed logs before starting missing
processes. Use `--report` to check the logs against the recorded build
without launching the host.

For external modules pass `--coverage DIR` to check the separate
`compare.py` probes before the first allocation measurement. Use the same
host paths, Java executable, policy names, artifacts and guests. The
result and source charge must match. Generated policies require paid work.
For example, after the [fixed-site comparison](#selection-and-host-costs) run

```sh
python3 "$dir/allocations.py" "$inputs" "$out/fixed-core" --hosts jvm \
  --cases coremark --policies vm folded fixed-aot fixed-class --build "$out/muted" \
  --rounds 2 --coverage "$out/columns-jvm"
python3 "$dir/verify_allocations.py" "$out/fixed-core/allocations.csv"
```

Repeat on Kotlin/WASI using `--cases kotlin` in another output directory.
On Native select `columns-native` and omit `fixed-class`. For CoreMark calls
select the five `+all+terminal` policies with the dispatched, inline,
shared, small and fallback configurations. For scrolling use the VM and
the three layout modes. For Fibonacci use the four policies in
[Recursion](#recursion) and its host. Point `--coverage` at each corresponding
comparison. Preserve the order of the policy names.

Verify the published process counts, rotation, losses, results and medians
from the per-process records with `verify_allocations.py`. The five earlier
sets (`allocations-before`, `-bounds`, `-types`, `-box-before` and
`-box-after`) predate the digest checks and require `--unbound`. Their
[original](results/allocation-processes-before.csv) commands and logs
matched the archived tables in all 172 processes and 1,340 probes. File
timestamps confirmed the order. The empty hash columns reflect the
absence of recorded input and binary hashes.

## Timings

For the independent control use the runtime checkout from before region
profiling and a fresh work directory outside it. [The staging script](baseline.py)
copies the matching guest driver, builds JVM and release Native and records
source and binary fingerprints in `control/baseline.json`.

```sh
python3 "$dir/baseline.py" "$originalCheckout" "$out/base"
control="$out/base/control"
```

The [first driver](results/control/base.json) and its [extension for the
compiler plugin](results/control/plugin.json) used the same register VM
sources. The extension adds a batch import, checks label bytes and passes
the default module features explicitly. Code budget, reuse, frames,
selection and fixed-site costs used the first driver. Enclosing regions,
recursion, plugin replay and CLI controls used the extension. The [optimizer
build](results/control/optimizer.json) uses the extended driver with the
runtime after the region work. Compare paired changes within each series.

On a [shared host](../module-study/README.md#shared-hosts) an optional
`KWASM_STUDY_MAX_LOAD` ceiling delays fresh launches outside the timed interval.
Keep the exact same guest files for all arms. The pinned Chasm embedding
supports CoreMark with the same clock, iteration count and score check,
Fibonacci at 30 and the [compiler plugin](../compiler-plugin/README.md)
with byte-for-byte result checks. Use `--control name directory` to include
another register-only build, including the cost of loading its libraries.
In these tables `setupNs` measures decode and link, `coldNs` the first
execution and `firstNs` their sum. Compare `firstNs` with the module
study’s `setupNs`. Compare CLI workloads by whole-process time.

```sh
python3 "$dir/compare.py" "$inputs" "$control" "$out/comparison" \
  --cases kotlin kotlin-echo compile scroll coremark fib --policies vm indexed
```

For additional steady comparisons, pass either or both of
`--chasm-kotlin "$dir/build"` and `--v8 "$(command -v node)"`.
[Chasm](src/commonMain/kotlin/io/heapy/kwasm/optimizing/ChasmWasi.kt) and
[Node](v8.mjs) implement the imports exercised by the CLI, Kotlin/WASI
tests, bindgen echo, WAT compilation, layout and scroll. Both also run
CoreMark and the [compiler plugin](../compiler-plugin/README.md#replay).
Use a Node build with Wasm GC and exception handling. The Node
fixture supplies Kotlin 2.5.0 `Random(0).nextBytes(8)` once per instance
when requested and rejects other random requests. Both adapters validate
the result on each call. Scroll first runs in separate diagnostic processes
that compare all 119 ordered placement calls against stepped execution.
Echo checks every reply byte. These comparisons include binding and host
costs. The external engines run without kwasm fuel and snapshot support.

Add `reg-dispatch reg-guard reg-inline aot-dispatch aot-guard aot-inline`
to `--policies` with `--cases kotlin kotlin-echo` for the trained build.
Use `--mode lifetime --max-calls 32` to time decode through each power
of two, starting cold. To extract individual warmup batches from a lifetime
run, use `python3 benchmarks/tools/process_order.py "$out/comparison/processes.csv" "$out/warmup.csv" --warmup --reference vm`.
The script subtracts successive cumulative times within each process before pairing.
Use `--crossover --reference vm --original original` on those same processes
to report the first sustained measured advantage over each control. The
`blockCheckedFrom` column requires both the ordinary paired interval and
the forward/reverse block interval to favor the option against **both**
controls from that point onward. Check `throughCalls` for thresholds reached
only at the final point. The maximum measured loss against each control
is descriptive, since its call count was selected after observing the data.
For `--mode phases --cases kotlin compile scroll`,
a separate warmed process creates a second Store using the decoded module
and cached artifact. It times link, first and next call. For scroll it
measures the time to the first placement import instead. Use separate
output directories and `--report` to revalidate recorded inputs.
A new series records digests of the executable or JVM classpath and each
process log. Reuse completed processes with `--resume` only with the
same artifacts, inputs, arm order and probe. Resume fails if any of them
change. Rebuild a report with `--report --tables NEW_DIRECTORY` to preserve
the captured tables. This still checks the recorded arm order and probe
even if the executables are gone. For older archives without settings,
use the original command order. Only reporting is supported for them.

To isolate the cost of the built-in execution totals, apply
[`counters.patch`](counters.patch) before building the study in another
checkout. Pass its output with `--build` and name every muted policy in
`--separate-coverage`. Each gets a separate metered execution. A nonzero
entry or exit counter during timing invalidates the run. Use the same
option without policy names for a `policy.py replay` of that build.
To verify these controls before reserving an idle machine for timing,
append `--coverage-only` first. Remove it and use `--resume` for the
measurement. The replay driver resumes these diagnostics automatically.
`processes.csv` records each process in launch order, with the observed
host load and its own phase, memory and instruction measurements.
`startedNs` is the wall clock in nanoseconds just before launch. The
order check verifies these timestamps when present. To resume, retain a
consecutive prefix of completed processes, including each log and JSON
receipt. Filling a hole after later trials would break the order pairing.

To recheck published tables without guest binaries, pass each summary
to [verify_trials.py](verify_trials.py). It reads the companion process
and coverage files, checks launch order, fuel, guest and plugin inputs
and recomputes the medians and paired intervals. The checker requires
separate coverage by default. With `--variant`, the coverage table records
both the policy name used for comparison and the execution mode requested
from its host. The checker enforces the underlying mode even for a renamed
build. Use `--metered` for runs with counters on
during timing, or `--exempt NAME` for an uninstrumented control. Only
`compare.py --report` also verifies each observation against its log.

```sh
python3 "$dir/verify_trials.py" --metered "$dir/results/edge-core.csv" "$dir/results/counters.csv" \
  "$dir/results/indexed.csv" "$dir/results/managed4.csv" "$dir/results/entry-time.csv" \
  "$dir/results/bounds-confirm.csv" "$dir/results/bounds-echo.csv" "$dir/results/cli.csv"
```

The six early series from `indexed` to `cli` retain the launch command,
guest hash, load and process counters in their local receipts. They
predate standalone build and log fingerprints and launch timestamps.
Replaying the logs reproduced all 1,462 interval rows. File creation and
write order agreed with the reconstructed order in each of 412 launches.
Use `--delays` with [process_order.py](../tools/process_order.py) to count
large wall and CPU gaps. Keep these records in the comparisons.

For a [sensitivity check](../module-study/README.md#combined-reports), run
`python3 benchmarks/tools/process_order.py "$out/comparison/processes.csv" "$out/order.csv" --reference vm`.
Add `--metrics firstNs process` for cold entry and process time, or a cumulative
column such as `total32Ns` for a reuse series. Add `--original original`
alongside `--reference vm` to split the paired difference in the metric's
own units into the new VM with optimization off minus the original
(`offDelta`) and the cost of enabling it (`optionDelta`). The means add
to `totalDelta`. Each interval uses the measured difference in every
round. The percentages and order checks still compare with `vm`.

```sh
python3 benchmarks/tools/process_order.py "$dir/results/counters-processes.csv" \
    "$out/counters-impact.csv" --reference vm --original original --metrics firstNs warmNs
```

`coverage.csv` records separately measured fuel, work and exits. All
policies for one input must agree on total fuel across both hosts. A
selected region must do paid work on the training input. A held-out
input can legitimately miss every site.

The `indexed` arm enables guarded indexed reads before instantiation.
Use `tier_coverage.py` to verify actual entries, results, total fuel and
per-site transitions on the same bytes. It rejects empty coverage and
mismatched host traces. It runs outside the timing window.

Each process performs a first invocation followed by fixed warmup and
seven measurement windows. Within each process compute the mean per call.
Report the median across processes and a paired 95% Student interval on
log ratios. Order rotates and reverses between processes. `setupNs`
includes decoding and linking, `coldNs` the first invocation and `firstNs`
their sum. CPU instructions and RSS describe the entire process.

## Suspension and cold recovery

[checkpoint.py](checkpoint.py) captures a Kotlin/WASI VM image with the guest
out of fuel, then uses two independent groups of fresh processes. Producers
check all captured bytes, the output prefix and the continuation in place.
Receivers load the VM image, resume and check both output streams and the
fuel balance. Both builds and the baseline must support the same snapshot
format. Keep the same guest and compiled site selection for the two builds.

Use the [counter patch](counters.patch) only for the timed build. Point
`counted` at the matching build without the patch. First verify the routes
by adding `--coverage-only` to this command. Resume from those receipts.

```sh
python3 "$dir/checkpoint.py" "$inputs" "$control" "$out/park" \
  --policies vm park-reg park-aot park-shared --rounds 8 --resume \
  --build "$muted" --coverage-build "$counted"
python3 "$dir/verify_trials.py" "$out/park/results.csv"
python3 benchmarks/tools/process_order.py "$out/park/processes.csv" "$out/park-order.csv" \
  --reference vm --original original --metrics totalNs process processCpuNs instructions
```

`totalNs` adds setup to suspension and capture for the producer, or to
restore and resume for the receiver. `sameStoreNs` is separate. The
summary's entries come from `coverage.csv`. The timing rows must have zero
counter entries. For a log replay replace `--resume` by `--report --tables
"$out/park-replay"`. The [first](results/checkpoint.csv) and [second](results/checkpoint-native.csv)
series predate separate proofs. Verify those two with `--metered` and use
their archived images only with the corresponding runtime revision.

## Cold CLI distributions

Use the [sample command](../../README.md#run-a-kotlin-script-as-a-wasi-command) when
measuring startup and delivered bytes. The general study classpath
includes benchmark and comparison libraries. The [distribution driver](../tools/cold-cli/distribution.py)
copies the same CLI sources onto three frozen checkout roots, with and
without Component Model support. The two forms of the 64 MiB limit are
equivalent for the default Wasm page size. Use the same JDK 17 for
building and launching. Set `suite` to the [component corpus](../../wasm-tck/components/README.md)
directory containing `sum-p1.wasm` and `sum-p2.wasm`.

```sh
tool=benchmarks/tools/cold-cli/distribution.py
cmd="$out/commands"
python3 "$tool" build "$cmd" original --root "$originalCheckout"
python3 "$tool" build "$cmd" opt --root "$optimizerCheckout"
python3 "$tool" build "$cmd" current --root "$latestCheckout"
python3 "$tool" verify "$cmd" original opt current --suite "$suite"
python3 "$tool" measure "$cmd" original opt current --suite "$suite" --rounds 16 --resume
```

Verification checks help, stats, the component command and its rejection
on the small distribution. The JVM artifact check excludes the optional
compiler, WAT tool, benchmark libraries and Chasm. Each timed process
runs the same sum and exits. No diagnostic flags or forced JVM compilation
are active. `packages.csv` records driver, runtime and image identities and
staged classpath or executable sizes. `command-processes.csv`
records per-launch observations. `commands.csv` compares with the
original and preceding runtime in each profile, and with the full package
of the same runtime for Preview 1. Treat the two guest binaries separately.

## Calls, exits and reentry

The runtime retries after progress. To reproduce the retired `+backedge`
and `+once` controls and the six-policy stack check below, apply
[the archived implementation](reentry.patch) with
`git apply benchmarks/optimizing/reentry.patch` in an isolated checkout
before building the study. Omit those two suffixes on the regular runtime.
The coverage verifier also accepts previously archived logs.

Generate the same methods for both hosts. Supply only stepped traces from
the unmodified training guests. The generator verifies the module digest.
It groups hot direct calls by caller and callee among eligible loops.
The first group tests one direct edge. `+all` includes the second group.
A standalone numeric callee is installed for the dispatcher control too.

```sh
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C \
  -Pkwasm.optimizingInput="$inputs/kotlin.wasm" \
  -Pkwasm.optimizingTrace="$out/jvm/kotlin/source.tsv" \
  -Pkwasm.callInput="$inputs/coremark.wasm" \
  -Pkwasm.callTrace="$out/jvm/coremark/source.tsv" \
  -Pkwasm.layoutInput="$inputs/guest.wasm" \
  -Pkwasm.layoutTrace="$out/jvm/scroll/source.tsv" \
  -Pkwasm.validatedStackChecks=false :optimizing-study:stageJvm \
  :optimizing-study:linkReleaseExecutableMacosArm64
python3 "$dir/call_report.py" "$inputs" "$out" "$out/edges" --case coremark \
  --policies vm terminal edge-dispatch edge-inline edge-shared \
  edge-inline+terminal edge-shared+terminal edge-dispatch+all+terminal \
  edge-inline+all+terminal edge-shared+all+terminal \
  edge-inline+all+terminal+backedge edge-shared+all+terminal+backedge \
  edge-shared+all+terminal+once edge-small edge-fallback \
  edge-small+all+terminal edge-fallback+all+terminal
python3 "$dir/call_report.py" "$inputs" "$out" "$out/edges" --case scroll \
  --policies vm terminal layout-dispatch layout-inline layout-shared \
  layout-inline+backedge layout-shared+once layout-small layout-fallback
python3 "$dir/call_report.py" "$inputs" "$out" "$out/edges" --case kotlin \
  --policies vm indexed aot-inline typed-inline typed-shared \
  typed-inline+backedge typed-shared+once
```

`terminal` changes the register VM. `+backedge` waits for a paid
backedge after a side exit. `+once` waits for a new invocation.
`small` limits the inline child to 64 source instructions instead of 256.
`fallback` uses a shared helper when the small limit rejects the inline
body. Identical generated bodies share a registry. The small-budget comparison
times those aliases separately to check the dispatch and fallback paths. The callee charge
is a subset of the parent's charge. The report checks side-exit opcodes,
the complete ordered placement stream, total fuel, guest results and
coverage on both hosts. The placement callback is absent in timing runs.

Pass the same policy names to `compare.py`. Use `--cases coremark fuel`
for otherwise identical unmetered and metered inputs, `--contrast terminal
edge-dispatch` for additional paired controls and `--mode phases --cases
scroll` for first placement. `--variant name policy build` includes a
separately staged build in the rotation. Never reuse an output folder across
different sets of controls.

For [string calls](results/edge-strings.csv) the diagnostic run used
`--rounds 4`, the seven Kotlin policies above and `--contrast aot-inline indexed`.
The other export, `kotlin-echo`, used `vm indexed aot-inline typed-shared`.
Both used the VM after the [bounds change](REGIONS.md#array-bounds) as
`--variant unsigned vm` in addition to the original and same-build controls.
Record every process. The [delay check](../module-study/README.md#shared-hosts)
identifies noisy comparisons in these captures.

For the counter comparison, use the same generated regions and the
same flags in two builds, with `counters.patch` applied only to `$muted`.

```sh
for entry in kotlin:typed-shared coremark:edge-shared+all+terminal scroll:layout-shared
do
  case_name=${entry%%:*}
  policy=${entry#*:}
  python3 "$dir/compare.py" "$inputs" "$control" "$out/counters-$case_name" \
    --build "$muted" --cases "$case_name" --rounds 4 --no-chasm \
    --policies vm "$policy" --separate-coverage vm "$policy" \
    --variant counted vm "$pool" --variant counted-code "$policy" "$pool" \
    --contrast counted counted-code
done
```

### Linking both edges

Use the counter-disabled build above for the [budget and reuse
decisions](REGIONS.md#code-budget-with-counters-disabled). The first run
measures warm calls. The other two start with a cold instance and report
cumulative time through each power of two. Keep all retries in the same
output directory with unchanged arguments.

```bash
export KWASM_STUDY_MAX_LOAD=20
function compare_linked_calls() {
  local series=$1
  shift
  python3 "$dir/compare.py" "$inputs" "$control" "$out/$series" --build "$muted" \
    --resume --rounds 8 --policies "${arms[@]}" --separate-coverage "${arms[@]}" "$@"
}
arms=(vm edge-dispatch+all+terminal edge-inline+all+terminal edge-shared+all+terminal
      edge-small+all+terminal edge-fallback+all+terminal)
compare_linked_calls budget --cases coremark fuel \
  --contrast edge-dispatch+all+terminal edge-inline+all+terminal edge-shared+all+terminal
arms=(vm edge-inline+all+terminal edge-shared+all+terminal)
compare_linked_calls reuse --cases coremark fuel --mode lifetime --max-calls 16 \
  --contrast edge-inline+all+terminal
arms=(vm layout-dispatch layout-inline layout-shared)
compare_linked_calls frames --cases scroll --mode lifetime --max-calls 16384 \
  --contrast layout-dispatch layout-inline
```

### Recursion

Build a separate host with `-Pkwasm.recursiveInput="$inputs/fib.wasm"`
in place of the training arguments. The generator requires one compiled
function with a recursive edge. The production dispatcher handles that
edge. Run the stack checks on the checked JVM build and again on both
release builds. Use the [counter patch](counters.patch) before building
the release hosts and point `muted` to that build directory.

```sh
java -cp "$muted/stage/classes:$muted/stage/lib/*" io.heapy.kwasm.optimizing.MainKt stack > "$out/stack-jvm.csv"
"$muted/bin/macosArm64/releaseExecutable/optimizing-study.kexe" stack > "$out/stack-native.csv"
cmp "$out/stack-jvm.csv" "$out/stack-native.csv"
arms=(vm recursive recursive+backedge recursive+once)
python3 "$dir/call_report.py" "$inputs" "$out" "$out/recursion" --case fib \
  --policies "${arms[@]}" --build "$muted" --warmups 0
python3 "$dir/compare.py" "$inputs" "$control" "$out/recursion/steady" --cases fib \
  --policies "${arms[@]}" --build "$muted" --separate-coverage "${arms[@]}" --contrast recursive --rounds 4
```

### Whole function versus the selected loop

Build the muted host above with `-Pkwasm.enclosingStudy=true` and only
the two `kwasm.optimizingInput` and `kwasm.optimizingTrace` arguments for
the training guest. The generator ranks loops by observed local typed calls
and picks the first loop both generators can lower. It then requires the
whole parent function to compile. A refusal stops this comparison.

```bash
arms=(vm indexed reg-inline aot-inline typed-shared outer-reg outer-dispatch outer-shared outer-inline)
python3 "$dir/call_report.py" "$inputs" "$out" "$out/enclosing" --build "$muted" \
  --case kotlin --policies "${arms[@]}"
function compare_enclosing_function() {
  local series=$1
  shift
  python3 "$dir/compare.py" "$inputs" "$control" "$out/enclosing/$series" \
    --build "$muted" --rounds 8 --policies "${arms[@]}" --separate-coverage "${arms[@]}" "$@"
}
compare_enclosing_function steady --cases kotlin --contrast indexed reg-inline aot-inline typed-shared outer-dispatch outer-shared
python3 "$dir/allocations.py" "$inputs" "$out/enclosing/allocations" --build "$muted" \
  --cases kotlin --policies "${arms[@]}" --rounds 2 --coverage "$out/enclosing/steady"
arms=(vm indexed typed-shared outer-reg outer-shared outer-inline)
compare_enclosing_function life --cases kotlin --mode lifetime --max-calls 64 --contrast indexed typed-shared
arms=(vm indexed outer-reg outer-shared)
compare_enclosing_function echo --cases kotlin-echo --contrast indexed
```

`outer-reg` and `outer-dispatch` run the whole function through managed
registers or Kotlin AOT and dispatch its direct call. `outer-shared`
and `outer-inline` compile that same call into a helper or into the parent.
All four keep the guarded field and indexed reads. Echo selects the same
artifact on another export of the same guest.

## Selection and host costs

Rebuild the calls experiment with `-Pkwasm.policyStudy=true`. Keep both
`source.tsv` and its sibling `tier.tsv` for each training input. Stage
the result by copying `stage/` and `bin/` from the study build to
`$out/pool`. For the expanded decoding control, apply
[`decoded.patch`](decoded.patch) with `patch -p1` in a separate checkout.
Repeat the same build using absolute paths to the same input files and
stage it in `$out/expanded`. The control retains the original code for
jump tables and charges five additional words per executable row to the
store limit. Include synthetic exits in this count. Decoding only source
sites failed the outer-loop branch differential tests on both hosts because
the target can be an extra `END` after the last source site.

```sh
python3 "$dir/policy.py" train "$inputs" "$out/prices" --profiles "$out" \
  --build "$out/pool" --budget 32768 --sensitivity
python3 "$dir/policy.py" audit "$inputs" "$out/audit" --profiles "$out" \
  --build "$out/muted" --plan "$out/prices"
python3 "$dir/policy.py" audit "$inputs" "$out/first" --first \
  --build "$out/muted" --plan "$out/prices"
python3 "$dir/policy.py" replay "$inputs" "$out/replay" --plan "$out/prices" \
  --original "$control" --build "$out/muted" --rounds 4 --separate-coverage
python3 "$dir/policy.py" replay "$inputs" "$out/life" --plan "$out/prices" \
  --original "$control" --build "$out/muted" --mode lifetime --max-calls 32 \
  --rounds 4 --separate-coverage
python3 "$dir/budget_check.py" "$out/prices" "$out/audit" "$out/check" \
  --first "$out/first" --replays "$out/replay" "$out/life"
python3 "$dir/fixed.py" "$inputs" "$out" "$out/fixed" \
  --build "$out/muted" --expanded "$out/expanded"
python3 "$dir/compare.py" "$inputs" "$control" "$out/columns-jvm" --hosts jvm \
  --cases coremark kotlin --build "$out/muted" --variant expanded vm "$out/expanded" \
  --policies vm fixed-aot fixed-class folded no-checkpoints --contrast fixed-aot \
  --separate-coverage vm fixed-aot fixed-class folded expanded
python3 "$dir/transfer.py" "$out/transfers" --build "$out/pool" --child
```

Generate at most twelve active innermost loops per input, ordered by
exclusive stepped work. Collect one trace with all installed, then time
the pool and its singleton subsets against the VM in opposite orders.
Calibration uses the median paired difference per mask. The scaled ridge
fit permits negative savings per unit of work and nonnegative charges
for entry, direct call, dynamic call, branch, other exits and dispatch.
Lookup and binding are measured separately. Predictions for one and 32
calls use the same generator byte limit. `frequency` uses function backedges,
`entries` uses per-loop entries and `closed` restricts the frequency policy
to closed loops. Every distinct mask gets one replay. A zero mask uses the
VM. Echo, metered CoreMark and WAT compilation reuse the choices from the
suite, unmetered CoreMark and scrolling. Keep the forecast for the original
input to expose the cost of a workload change. `audit` checks the reached
sites, results and fuel separately. The two CoreMark modes share one
fuel-counted diagnostic. Training and audit captures bind their guest,
command, input, executable and output hashes. `--report` never starts
a guest. Historical captures without all digests support reporting only.

The offline [budget check](budget_check.py) enumerates legal combinations
of at most 16 sites. It checks every selected cost against the original
rates and [shared preparation](results/prices/shared.csv), then calculates
the same estimate using the work observed in the audit. Reproduce the
[selection bounds](results/prices/bounds.csv) and [input effects](results/prices/repriced.csv)
from the checked-in tables without a compiler or guest.

```sh
python3 "$dir/budget_check.py" "$dir/results/prices" "$dir/results/prices" "$out/check" \
    --first "$dir/results/prices/first"
```

The optional `--first` audit uses the first invocation with no warmup,
including lazy initialization inside the guest. The standard audit traces
the second invocation. `phases.csv` applies the original mask and rates to
both. `--replays` first checks the cold traces against the independent
metered runs for each replay. In `errors.csv`, for each nonempty selection,
`inputNs` is the part of the prediction error removed by using the warm
work of the replay input. `firstNs` is the further change from charging
the first invocation at its own work count. A warm sample has no first
call. `residualNs` includes errors in unit prices and setup, later changes
in work and timing noise. The three signed terms sum to the original
prediction minus the observed saving. Compute differences from the
published estimates after rounding to nanoseconds. The model retains
the original precision for selection and break-even estimates.
These are post-hoc diagnostics.
The decision uses the unadjusted prediction.

Use `train --sensitivity` in the same output directory to reuse the
captured observations. `pairs.csv` records both timings and the order for
every measurement. `sensitivity.csv` reports selections after fitting each
training process on its own and after scaling each paired relative saving
by the workload's median VM cost. Setup prices remain fixed. These fits
diagnose the training data. They do not select an arm on the replay input.
In `validation.csv` the held process supplies only the VM duration and
observed savings for checking the other process's prediction. Compare
the previous observation, the fitted price, a fit with zero dispatch
cost and a fit weighted by reciprocal squared VM duration per mask.
`weighted` selects for 32 calls using that last fit across both processes.
Calibration retains entry counters to check every trial. Build `muted`
with `counters.patch` and `expanded` with both patches for replay.

In `prediction.csv` a positive saving means a faster arm. The error
subtracts the median within-pair saving from the forecast. Percentage
intervals use paired log time ratios. `reuse.csv` gives the first whole
call with positive predicted cumulative savings and the first measured
power of two whose upper 95% bound stays below zero through the last
sample. The latter is blank for an inconclusive series or the VM.
`strategies.csv` compares the actual process pairs with frequency and
closed-loop selection directly. When two strategies select identical
code, `sameMask=1` identifies the shared observations. Their intervals
are blank. The forecast for each workload still uses its training input.

Repeat the comparison in `columns-native` with `--hosts native` and omit both occurrences of `fixed-class`.
`fixed.py` requires the same charged operations, entries and exits for
each selected region and unchanged coverage elsewhere. `folded` changes
only plan lookup. `no-checkpoints` is a diagnostic for non-suspending guests.

### Size of an isolated registry

[generated_size.py](generated_size.py) links each Kotlin registry separately
into the same macOS ARM64 and JVM 17 [module study](../module-study/README.md)
host as a VM-only control. Use a clean checkout, the same JDK and Kotlin/Native
toolchain, and the same absolute input paths throughout. Keep the metered
`coverage-*.log`, receipts and settings produced with `--separate-coverage`.
The plugin uses the WAT graph for training and Core for the measured call.
Place its [three files](../compiler-plugin/README.md#replay) alongside
`coremark.wasm`, `kotlin.wasm`, `guest.wasm` and `fib.wasm`.

```sh
./gradlew -Pkwasm.optimizingStudy=true -Pkwasm.registerVariant=C \
  -Pkwasm.policyStudy=true -Pkwasm.enclosingStudy=true \
  -Pkwasm.optimizingInput="$inputs/kotlin.wasm" -Pkwasm.optimizingTrace="$out/jvm/kotlin/source.tsv" \
  -Pkwasm.callInput="$inputs/coremark.wasm" -Pkwasm.callTrace="$out/jvm/coremark/source.tsv" \
  -Pkwasm.layoutInput="$inputs/guest.wasm" -Pkwasm.layoutTrace="$out/jvm/scroll/source.tsv" \
  -Pkwasm.recursiveInput="$inputs/fib.wasm" -Pkwasm.profileInput="$inputs/plugin.wasm" \
  -Pkwasm.profileTrace="$watProfiles/jvm/plugin/source.tsv" -Pkwasm.validatedStackChecks=false \
  :optimizing-study:generateRegions --rerun > "$out/regions.log"

python3 "$dir/generated_size.py" . "$inputs" "$out/regions.log" "$out/packages" \
  --item coremark edge-inline+all+terminal EdgeInline "$out/coremark" \
  --item kotlin fixed-aot FixedTyped "$out/columns-{host}" --resume
```

Append `--item CASE POLICY REGISTRY DIRECTORY` for each additional row pair
in [registry-sizes.csv](results/registry-sizes.csv). Use the directory passed
to `compare.py`, with optional `{host}` for split runs. Output can grow only
by appending complete pairs. Substitute `--report` for `--resume` to recheck
the recorded sources, packages and executions without rebuilding or invoking
a guest. `verify_trials.py --registries FILE TABLE...` checks the published
pair of links for every registry against the separate coverage of the
supplied timing tables.

`kotlinBytes` counts UTF-8 registry and implementation files. `generatedBytes`
counts JVM class files or the sum of spans from each generated Kotlin/Native
text symbol to the next text symbol (`nm -n`, including alignment). This
estimate excludes code folded into the host. `deltaBytes` subtracts the
control's complete staged classes and libraries or release executable.
It includes installation, metadata, linker layout and changes in reachable
runtime code. Both packages contain the same benchmark drivers and exclude
the compiler and guest files. `hiddenClassBytes` counts the raw JVM bytecode
for the same sites before loading. Do not equate it with package growth or
HotSpot machine code.

### Sample at the same sites

Use an unmuted study build for recording. Keep the checkout that supplied
its core jar for Kotlin source maps. Use separate output folders for the
two host comparisons above (`columns-jvm` and `columns-native`). Their
`coverage-*.log` probes measure one export, [fixed.py](fixed.py) measures
one warmed invocation. Join both to the [recordings](results/fixed-samples.csv).

```sh
captures="$out/captures"
for mode in vm folded fixed-aot fixed-class; do
  python3 "$dir/host_samples.py" "$inputs" "$captures/jfr-$mode" --build "$out/pool" \
    --hosts jvm --cases kotlin coremark --policy "$mode" --seconds 16 --resume
  if [ "$mode" != fixed-class ]; then
    python3 "$dir/host_samples.py" "$inputs" "$captures/native-$mode" --build "$out/pool" \
      --hosts native --cases kotlin coremark --policy "$mode" --seconds 16 --resume
  fi
done
python3 "$dir/jfr_cost.py" "$out/pool" "$out/fixed-lines.csv" --seconds 16 \
  --record vm="$captures/jfr-vm" --record folded="$captures/jfr-folded" \
  --record fixed-class="$captures/jfr-fixed-class" --record fixed-aot="$captures/jfr-fixed-aot"
python3 "$dir/fixed_samples.py" "$inputs" "$out/fixed/fixed.csv" "$captures" "$out" \
  --lines "$out/fixed-lines.csv" --jvm "$out/columns-jvm" --native "$out/columns-native"
```

`batchCalls` and `batchNs` cover the entire batch including the lead-in and
tail. The sample window is shorter. Use [fixed-lines.csv](results/fixed-lines.csv)
for one category per main-thread sample, starting at the first kwasm frame.
[fixed-methods.csv](results/fixed-methods.csv) lists the top 15 leaf and
inclusive methods on each host. Inclusive counts can overlap.

New `profile.json` files bind each capture to the policy, duration, log,
recording and staged artifacts. Use `--resume` to skip complete captures
with matching input hashes, command and binaries. Archive incomplete
captures first. JVM classification verifies the classpath.
On JVM the sample window ends one second before the end of the invocation
batch, bounded by the observed output markers and the guest timer.
A delayed shutdown cannot extend that window. Older recordings without
markers use the last main-thread sample as the end anchor.
On macOS start `sample` two seconds after the first invocation marker.
JFR can concentrate samples at backedges. Use timing and retired instructions
for comparisons of dispatch cost.
