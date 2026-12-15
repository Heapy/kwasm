#!/usr/bin/env bash
# Keep external workloads and build steps outside the history comparison.
set -euo pipefail

target="${KWASM_TARGET:?}"
external=(":benchmarks:${target}ExternalComparisonReport")
case "$target" in
  jvm) external+=(":benchmarks:performanceGateToolTest") ;;
  linuxX64|macosArm64) ;;
  *) echo "Unsupported benchmark target $target" >&2; exit 2 ;;
esac

measure="$(dirname "$0")/measure-benchmark-baseline.sh"
flags=(--stacktrace)
baseline=""
case "${COMPARE_WITH_MAIN:?}" in
  true)
    : "${BASELINE_REVISION:?}"
    # Reject incompatible inputs before paying for the external profile.
    bash "$measure" "$target" "$BASELINE_REVISION" --check-only
    # Use a fresh Gradle JVM for each profile.
    flags+=(--no-build-cache --no-daemon)
    ;;
  false) ;;
  *) echo "COMPARE_WITH_MAIN must be true or false" >&2; exit 2 ;;
esac

./gradlew "${flags[@]}" "${external[@]}"
if [[ "$COMPARE_WITH_MAIN" == true ]]; then
  bash "$measure" "$target" "$BASELINE_REVISION" --paired
  if [[ "$target" == macosArm64 ]]; then
    exec python3 "$(dirname "$0")/measure_macos_history.py"
  fi
  if [[ "$target" == jvm ]]; then
    flags+=(--init-script "$(cd "$(dirname "$0")" && pwd)/benchmark-history.init.gradle")
  fi
  baseline="benchmarks/build/performance/history/$target/baseline.json"
fi
./gradlew "${flags[@]}" \
  ":benchmarks:${target}PerformanceGate" \
  "-Pkwasm.benchmark.externalComparisons=benchmarks/build/performance/external-comparisons-${target}.json" \
  "-Pkwasm.benchmark.baseline=$baseline" \
  -Pkwasm.benchmark.enforceCheckpointOverhead=false
