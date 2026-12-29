#!/usr/bin/env bash
# Inspect the actual Kotlin/Native release binary and the source emitted for the audio guest.
set -euo pipefail
binary=${1:?path to the host release vector-study.kexe}
if [[ "$binary" != /* ]]; then binary="$PWD/$binary"; fi
cd "$(dirname "$0")"
out=build/assembly
mkdir -p "$out"
/usr/bin/clang -O3 -Wall -Wextra -Werror -I src/nativeInterop/cinterop -I ../../wasm-vector/src/nativeInterop/cinterop loop-test.c -o "$out/loop-test"
"$out/loop-test"
/usr/bin/clang -O3 -Wall -Wextra -Werror -I src/nativeInterop/cinterop -I ../../wasm-vector/src/nativeInterop/cinterop assembly.c -o "$out/source"
"$out/source" > "$out/leaf.c"
/usr/bin/clang -O3 -fPIC -c "$out/leaf.c" -o "$out/leaf.o"
if [ "$(uname -s)" = Darwin ]; then
    : > "$out/operations.asm"
    otool -tvV "$binary" | awk -v single="$out/operations.asm" '
        /^[^[:space:]]+:$/ { op = /^_kwasm_neon:$/; loop = /^_kwasm_(neon_loop|transfer):$/ }
        op { print > single }
        loop { print }
    ' > "$out/kernels.asm"
    otool -tvV "$out/leaf.o" > "$out/leaf.asm"
else
    for symbol in kwasm_neon kwasm_sse2 kwasm_sse41 kwasm_avx2; do
        objdump -d --disassemble="$symbol" "$binary" >&3
        objdump -d --disassemble="${symbol}_loop" "$binary"
    done 3> "$out/operations.asm" > "$out/kernels.asm"
    objdump -d --disassemble=kwasm_transfer "$binary" >> "$out/kernels.asm"
    objdump -d "$out/leaf.o" > "$out/leaf.asm"
fi
cat "$out/operations.asm" "$out/kernels.asm" "$out/leaf.asm"
grep -q 'kwasm_transfer' "$out/kernels.asm"
if grep -Eq '[[:space:]](callq?|bl)[[:space:]].*kwasm_' "$out/kernels.asm"; then
    echo "Expected SIMD operations to be inlined in the AOT loop" >&2
    exit 1
fi
case "$(uname -m)" in
    arm64|aarch64)
        for op in add sub mul; do
            grep -Eq "$op.*\.4s" "$out/kernels.asm"
            grep -Eq "$op.*\.4s" "$out/operations.asm"
        done
        grep -Eq 'add.*\.4s' "$out/leaf.asm"
        ;;
    x86_64)
        for op in paddd psubd pmuludq pmulld vpaddd vpsubd vpmulld; do
            grep -Eq "[[:space:]]$op[[:space:]]" "$out/kernels.asm"
            grep -Eq "[[:space:]]$op[[:space:]]" "$out/operations.asm"
        done
        grep -q paddd "$out/leaf.asm"
        ;;
    *) exit 2 ;;
esac
