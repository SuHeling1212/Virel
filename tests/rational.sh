#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes "${3:-16384}"
    python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/numbers/rational.vir "$(python3 tests/rational_expected.py)"
expected=$(python3 tests/rational_cases.py "$TMP/rational-random.vir")
VIREL_TRACE_STEPS=5000000 check "$TMP/rational-random.vir" "$expected" 32768
VIREL_TRACE_STEPS=3000000 check tests/fixtures/numbers/rational-pressure.vir 'true\n[20/3, 4, 20/7]\nBox { a: 21/10, values: [1/5, 3/10] }\ntrue\ntrue' 4096
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "${2:-Virel trap: integer, division or stack safety violation}" 4096
}
trapcase 'x=0.5; y=0; io.println(x/y)'
trapcase 'x=0; y=-1; io.println(x**y)'
trapcase 'x=0.5; y=0.3; io.println(x**y)'
trapcase 'x=0.5; io.println(x%2)'
trapcase 'a=[1]; x=0.5; io.println(a[x])' 'Virel trap: collection bounds or heap capacity violation'
trapcase 'x=0.5; io.println(string.fromCodePoint(x))' 'Virel trap: invalid Unicode scalar'
echo 'Canonical exact rational suite passed.'
