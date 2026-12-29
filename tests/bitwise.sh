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
check tests/fixtures/numbers/bitwise.vir "$(python3 tests/bitwise_expected.py)"
expected=$(python3 tests/bitwise_cases.py "$TMP/random.vir")
VIREL_TRACE_STEPS=3000000 check "$TMP/random.vir" "$expected" 32768
check tests/fixtures/numbers/bitwise-pressure.vir '1020847100762815390390123822295304634426\n340282366920938463463374607431768211456\n-18446744073709551617' 4096
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "${2:-Virel trap: integer, division or stack safety violation}" 4096
}
trapcase 'x=0.5; io.println(x&1)'
trapcase 'x=0.5; io.println(~x)'
trapcase 'x=1; n=0.5; io.println(x<<n)'
trapcase 'x=1; n=-1; io.println(x>>n)'
trapcase 'x=1; n=-18446744073709551616; io.println(x<<n)'
trapcase 'x=1; n=18446744073709551616; io.println(x<<n)' 'Virel trap: collection bounds or heap capacity violation'
echo 'Arbitrary signed integer bit operations suite passed.'
