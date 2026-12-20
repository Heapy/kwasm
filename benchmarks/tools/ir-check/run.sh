#!/usr/bin/env bash
set -eu
if [ "$#" -eq 0 ]; then
    echo "usage: bash $0 MODULE.wasm ..." >&2
    exit 2
fi

out=benchmarks/build/ir-check
mkdir -p "$out"
core=wasm-core/src/io/heapy/kwasm
loader=kotlin/io/heapy/kwasm/benchmarks
sources=(
    "$core"/binary/*.kt "$core"/ir/*.kt
    wasm-annotations/src/commonMain/kotlin/io/heapy/kwasm/*.kt
    "benchmarks/src/commonMain/$loader/PlatformBinary.kt"
    benchmarks/tools/ir-check/Check.kt
)
common=$(IFS=,; echo "${sources[*]}")
options=(
    -Xmulti-platform -Xexpect-actual-classes -Xcommon-sources="$common"
    -opt-in=io.heapy.kwasm.ExperimentalKwasmApi -opt-in=io.heapy.kwasm.InternalKwasmApi
)

kotlinc "${options[@]}" -Xjdk-release=17 "${sources[@]}" "benchmarks/src/jvmMain/$loader/PlatformBinary.jvm.kt" \
    -include-runtime -d "$out/check.jar"
"${JAVA:-java}" -cp "$out/check.jar" CheckKt "$@" > "$out/jvm.txt"
"${KOTLINC_NATIVE:-kotlinc-native}" "${options[@]}" "${sources[@]}" \
    "benchmarks/src/nativeMain/$loader/PlatformBinary.native.kt" -o "$out/check"
"$out/check.kexe" "$@" > "$out/native.txt"
diff -u "$out/jvm.txt" "$out/native.txt"
cat "$out/jvm.txt"
