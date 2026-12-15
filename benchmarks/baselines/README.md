# Performance baselines

No measured score is checked in here yet.

The manual Performance workflow offers a `compare_with_main` input. When
selected, the workflow resolves `main` once. Each runner measures this revision
and the candidate with the same fixture. The workflow saves both commit IDs,
the raw baseline measurements and the normalized report under
`performance/history/<target>/` in the performance artifact.

The external comparison runs first. Separate Gradle invocations finish both
builds before collecting the history profiles, with the build cache disabled
and a fresh Gradle JVM per invocation. JVM and Linux run main then candidate.
For the paired JVM history only, the same Gradle init script passes `-Xbatch`
to both JMH runs so the JIT compiles in the foreground. Ordinary profiles
and the external comparison keep their original JVM settings.

On macOS, a single pair can exceed the 10% threshold even on the same
commit. The manual comparison collects eight complete profiles per version
in the fixed order **ABBA BAAB BAAB ABBA**, where A is main and B is the
candidate. The index sums, squared index sums and cubed index sums match
between versions. This balances drift through cubic order in round number,
though a busy shared runner can still skew results.
`rounds/` retains all sixteen raw reports, with no drops or score-based retries.
The gate compares the arithmetic means of the eight process scores per
workload (40 measured iterations per version). The approximate 95% error
half-width uses the [Student t critical value](https://www.itl.nist.gov/div898/handbook/eda/section3/eda3672.htm)
for seven degrees of freedom times the standard error of those eight scores.
The same 10% limit applies to every workload regardless of uncertainty.

With the input off, self-history reports `bootstrap`. The workflow never
uses a cached time from another runner as a baseline. To compare on a stable
local machine, supply the matching normalized report through
`-Pkwasm.benchmark.baseline=/absolute/path/to/current-<target>.json`.

`external-unmeasured.json` is deliberately an empty, machine-readable state.
It must not be interpreted as a passing Chasm or Chicory comparison. Add
records only after running the pinned commits in `../upstreams.lock.json` on
the same machine and under the same harness settings as kwasm. Every record
must satisfy `external-comparisons.schema.json`.

Wasmtime/Cranelift evidence is deliberately separate and informational. A
generated `compiled-reference-<target>.json` must satisfy
`compiled-reference.schema.json`; it is not an external-comparison record or
an input to a performance gate.
