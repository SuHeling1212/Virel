#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
if command -v sha256sum >/dev/null; then HASH=$(sha256sum "$ROOT/src/Virelc.java" | cut -d' ' -f1)
else HASH=$(shasum -a 256 "$ROOT/src/Virelc.java" | cut -d' ' -f1); fi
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
