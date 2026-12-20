#!/usr/bin/env bash
# Inspect the actual Kotlin/Native release binary and the source emitted for the audio guest.
set -euo pipefail
binary=${1:?path to the host release vector-study.kexe}
if [[ "$binary" != /* ]]; then binary="$PWD/$binary"; fi
cd "$(dirname "$0")"
out=build/assembly
mkdir -p "$out"
/usr/bin/clang -O3 -Wall -Wextra -Werror -I src/nativeInterop/cinterop assembly.c -o "$out/source"
"$out/source" > "$out/leaf.c"
/usr/bin/clang -O3 -fPIC -c "$out/leaf.c" -o "$out/leaf.o"
if [ "$(uname -s)" = Darwin ]; then
    otool -tvV "$binary" | awk '/^_kwasm_neon:/{show=1; print; next} /^[^[:space:]]+:$/{show=0} show' > "$out/kernels.asm"
    otool -tvV "$out/leaf.o" > "$out/leaf.asm"
else
    for symbol in kwasm_neon kwasm_sse2 kwasm_sse41 kwasm_avx2; do
        objdump -d --disassemble="$symbol" "$binary"
    done > "$out/kernels.asm"
    objdump -d "$out/leaf.o" > "$out/leaf.asm"
fi
cat "$out/kernels.asm" "$out/leaf.asm"
case "$(uname -m)" in
    arm64|aarch64)
        for op in add sub mul; do
            grep -Eq "$op.*\.4s" "$out/kernels.asm"
        done
        grep -Eq 'add.*\.4s' "$out/leaf.asm"
        ;;
    x86_64)
        for op in paddd psubd pmuludq pmulld vpaddd vpmulld; do
            grep -Eq "[[:space:]]$op[[:space:]]" "$out/kernels.asm"
        done
        grep -q paddd "$out/leaf.asm"
        ;;
    *) exit 2 ;;
esac
