#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/numbers/representation.vir -o "$TMP/kernel.elf" --heap-bytes 4096
python3 tests/check_elf.py "$TMP/kernel.elf" "$(python3 tests/number_rep_expected.py)"
printf '%s\n' 'a=[1]; i=4611686018427387904; io.println(a[i])' > "$TMP/bad.vir"
./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"
python3 tests/check_elf.py "$TMP/bad.elf" 'Virel trap: collection bounds or heap capacity violation'
printf '%s\n' 's="a"; i=-4611686018427387905; io.println(s[i])' > "$TMP/bad.vir"
./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"
python3 tests/check_elf.py "$TMP/bad.elf" 'Virel trap: collection bounds or heap capacity violation'
echo 'Tagged number representation suite passed.'
