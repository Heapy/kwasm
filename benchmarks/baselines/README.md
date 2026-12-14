# Performance baselines

No measured score is checked in here yet.

The manual Performance workflow offers a `compare_with_main` input. When
selected, the workflow resolves `main` once. Each runner measures this revision
and the candidate with the same fixture. The workflow saves both commit IDs,
the raw baseline measurements and the normalized report under
`performance/history/<target>/` in the performance artifact.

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
