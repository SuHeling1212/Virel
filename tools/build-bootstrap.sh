#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
if command -v sha256sum >/dev/null; then hash() { sha256sum "$@"; }
else hash() { shasum -a 256 "$@"; }; fi
HASH=$(hash src/*.java tools/BuildBootstrap.java | hash | cut -d' ' -f1)
DIR="$ROOT/build/bootstrap"
mkdir -p "$DIR"
OUT="$DIR/$HASH"
if [ ! -f "$OUT/Virelc.class" ]; then
    TMP=$(mktemp -d "$DIR/tmp.XXXXXX")
    trap 'rm -rf "$TMP"' EXIT HUP INT TERM
    java "$ROOT/tools/BuildBootstrap.java" "$ROOT/src/Virelc.java" "$TMP"
    if [ ! -e "$OUT" ]; then mv "$TMP" "$OUT"; fi
fi
test -f "$OUT/Virelc.class"
printf '%s\n' "$OUT"
