#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/array-kernel.vir -o "$TMP/arrays.elf"
python3 tests/check_elf.py "$TMP/arrays.elf" '[1, 9, 3]\n[5, 2, 3]\n3\n9\ntrue\ntrue\n[-8, -8, -8]\n13\n[]\n13\n[100, 9, 3]\n22'
checktrap() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    ./virelc --target arm64-virt-runtime "$TMP/trap.vir" -o "$TMP/trap.elf"
    python3 tests/check_elf.py "$TMP/trap.elf" 'Virel trap: collection bounds or heap capacity violation'
}
checktrap 'a=[1]; io.println(a[-1])'
checktrap 'a=[1]; io.println(a[1])'
checktrap 'a=[1]; a[1]=2'
checktrap 'a=[]; a[0]+=2'
checktrap 'a=array.fill(-1,0)'
checktrap 'a=array.fill(9223372036854775807,0)'
checktrap 'a=array.fill(2097152,0)'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then
        echo 'Invalid array source accepted' >&2; exit 1
    fi
    test ! -e "$TMP/bad.elf"
}
reject 'a=[true,1]'
reject 'a=[1]; io.println(a[true])'
reject 'a=[1]; a[0]=false'
reject 'a=[1]; io.println(a+1)'
reject 'a=[1]; io.println(a==1)'
reject 'a=1; io.println(a[0])'
reject 'a=[1]; a=1'
reject 'a=[1]; a[0][0]=2'
reject 'for x in [] {}; io.println(x)'
echo 'P3a checked array suite passed.'
