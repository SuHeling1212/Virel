#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
echo 'io.println(2 ** 100 / 7)' >"$tmp/main.vir"
compile() { ./virelc --target arm64-el0 "$tmp/main.vir" -o "$tmp/app" "$@"; }
compile
cp "$tmp/app" "$tmp/default"
for level in 0 1 2 3; do
    compile --opt-level "$level"
    test -s "$tmp/app"
    if [ "$level" = 2 ]; then cmp "$tmp/app" "$tmp/default"; fi
    compile --heap-mode fixed --opt-level "$level"
done
if compile --opt-level 4 2>/dev/null; then exit 1; fi
if compile --opt-level 1 --opt-level 2 2>/dev/null; then exit 1; fi
