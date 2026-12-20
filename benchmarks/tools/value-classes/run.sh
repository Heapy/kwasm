#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
out=../../build/value-classes
mkdir -p "$out"

kotlinc -Xfull-value-classes -Xjdk-release=17 Probe.kt Jvm.kt -include-runtime -d "$out/probe.jar"
"${KOTLINC_NATIVE:-kotlinc-native}" -opt -Xfull-value-classes -Xmulti-platform \
    -Xcommon-sources=Probe.kt Probe.kt Native.kt "$@" -o "$out/probe"

# Subtract two fresh processes per host to remove fixed initialization and header costs.
for encoding in packed inline full data site-full site-data; do
    small=1048576
    large=2097152
    j1=$("${JAVA:-java}" -Xbatch -jar "$out/probe.jar" "$encoding" "$small")
    j2=$("${JAVA:-java}" -Xbatch -jar "$out/probe.jar" "$encoding" "$large")
    n1=$("$out/probe.kexe" "$encoding" "$small")
    n2=$("$out/probe.kexe" "$encoding" "$large")
    awk -v mode="$encoding" -v jvm="$((j2-j1))" -v native="$((n2-n1))" -v n="$((large-small))" \
        'BEGIN { printf "%s JVM=%.3f Native=%.3f bytes/element\n", mode, jvm/n, native/n }'
done
