#!/bin/sh
set -eu
cd "$(dirname "$0")"
src=../../main/cpp/speexdsp
out=$(mktemp -d)
trap 'rm -f "$out/echo-test"; rmdir "$out"' EXIT
cc -O2 -pthread -I"$src/../rnnoise/include" -DFLOATING_POINT -DUSE_SMALLFT -DEXPORT= -I"$src/include" \
    -I"$src/.." stereo_echo_test.c "$src/../voice_dsp.c" "$src"/libspeexdsp/*.c "$src"/../rnnoise/src/*.c -lm -o "$out/echo-test"
"$out/echo-test"
