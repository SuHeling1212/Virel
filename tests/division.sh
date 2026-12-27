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
check examples/numbers/division.vir "$(python3 tests/division_expected.py)"
expected=$(python3 tests/division_cases.py "$TMP/random.vir")
check "$TMP/random.vir" "$expected"
VIREL_TRACE_STEPS=3000000 check examples/numbers/division-pressure.vir '25\n24\n340282366920938463463374607431768211456' 4096
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "${2:-Virel trap: integer, division or stack safety violation}" 4096
}
trapcase 'a=340282366920938463463374607431768211456; io.println(a/0)'
trapcase 'a=340282366920938463463374607431768211457; io.println(a/2)'
trapcase 'a=-340282366920938463463374607431768211456; io.println(a%2)'
trapcase 'a=2; n=-1; io.println(a**n)'
trapcase 'a=2; n=-18446744073709551616; io.println(a**n)'
trapcase 'a=2; n=18446744073709551616; io.println(a**n)' 'Virel trap: collection bounds or heap capacity violation'
echo 'Native arbitrary precision integer division/remainder/power suite passed.'
