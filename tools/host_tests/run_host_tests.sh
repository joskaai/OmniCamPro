#!/usr/bin/env bash
# Tests de host (sin Android): verifican el escritor DNG y el bokeh.
# Usa zig c++ (no requiere NDK) o tu clang/g++ local.
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
CPP="$HERE/../../app/src/main/cpp"
OUT="$(mktemp -d)"
if command -v zig >/dev/null 2>&1; then CXX="zig c++"; else CXX="${CXX:-c++}"; fi
$CXX -std=c++20 -O2 -I"$CPP" -o "$OUT/test_dng"   "$HERE/test_dng.cpp"   "$CPP/RawProcessor.cpp"
$CXX -std=c++20 -O2 -I"$CPP" -o "$OUT/test_bokeh" "$HERE/test_bokeh.cpp" "$CPP/Bokeh.cpp"
"$OUT/test_dng"
"$OUT/test_bokeh"
echo "Host tests OK"
