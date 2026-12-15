#!/usr/bin/env bash
# Measure a fresh main checkout on the same runner as the candidate.
set -euo pipefail

target="${1:?usage: measure-benchmark-baseline.sh <jvm|linuxX64|macosArm64> <main-commit>}"
revision="${2:?missing main commit}"
case "$target" in
  jvm) profile=Jvm ;;
  linuxX64) profile=LinuxX64 ;;
  macosArm64) profile=MacosArm64 ;;
  *) echo "Unsupported baseline target $target" >&2; exit 2 ;;
esac

base=build/history-main
out="benchmarks/build/performance/history/$target"
if [[ ! -d "$base/.git" || -e "$base/benchmarks/build/reports/benchmarks/main" || -e "$out" ]]; then
  echo "History comparison needs a fresh checkout of main and an empty evidence path" >&2
  exit 1
fi

if [[ "$(git -C "$base" rev-parse HEAD)" != "$revision" ]]; then
  echo "History checkout does not match the selected main commit" >&2
  exit 1
fi

# Equal names do not prove equal workloads. Refuse comparisons across changes
# to the benchmark sources, profiles, or upstream fixture pins.
for path in benchmarks/src benchmarks/build.gradle.kts benchmarks/upstreams.lock.json; do
  if ! diff -qr "$base/$path" "$path"; then
    echo "Cannot compare different benchmark inputs in $path" >&2
    exit 1
  fi
done

case "${3:-}" in
  --check-only) exit 0 ;;
  ""|--paired) ;;
  *) echo "Unexpected comparison option: $3" >&2; exit 2 ;;
esac

mkdir -p "$out"
printf '%s\n' "$revision" > "$out/baseline-commit.txt"
git rev-parse HEAD > "$out/candidate-commit.txt"
# The first Native execution may generate new benchmark metadata. Finish
# any resulting relink of the candidate before starting the baseline.
if [[ "$target" == jvm ]]; then
  build=jvmBenchmarkCompile
else
  build="link${profile}BenchmarkReleaseExecutable${profile}"
fi
if [[ "${3:-}" == --paired ]]; then
  ./gradlew --stacktrace --no-build-cache --no-daemon ":benchmarks:$build"
fi
(cd "$base" && ./gradlew --stacktrace --no-build-cache --no-daemon ":benchmarks:$build")

if [[ "${3:-}" == --paired && "$target" == macosArm64 ]]; then
  # The caller runs both prepared executables in alternating order.
  exit 0
fi
normalize=(--stacktrace --no-build-cache --no-daemon)
if [[ "${3:-}" == --paired && "$target" == jvm ]]; then
  normalize+=(--init-script "$(cd "$(dirname "$0")" && pwd)/benchmark-history.init.gradle")
fi
(
  cd "$base"
  ./gradlew "${normalize[@]}" ":benchmarks:normalize${profile}Benchmark"
)
cp "$base/benchmarks/build/performance/current-$target.json" "$out/baseline.json"
cp -R "$base/benchmarks/build/reports/benchmarks/main" "$out/raw"
