#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
expected='[1, 1, 1, 1]\n1\n[2/3, 2/3, 4/9, 2/3]\n[100000000000000000000, 100000000000000000000, 10000000000000000000000000000000000000000, 100000000000000000000]\n50\nVirel0\n4\n2'
for level in 0 1 2 3; do
    ./virelc --target arm64-virt-runtime tests/fixtures/optimization/kernel.vir -o "$TMP/o$level.elf" --opt-level "$level" > "$TMP/o$level.log"
    cat "$TMP/o$level.log"
    python3 tests/check_elf.py "$TMP/o$level.elf" "$expected"
done
grep -q 'rules=0, folds=0, DAG reuse=0' "$TMP/o0.log"
grep -Eq 'rules=[1-9][0-9]*, folds=0, DAG reuse=0' "$TMP/o1.log"
grep -Eq 'rules=[1-9][0-9]*, folds=[1-9][0-9]*, DAG reuse=[1-9][0-9]*' "$TMP/o2.log"
test "$(wc -c < "$TMP/o2.elf")" -lt "$(wc -c < "$TMP/o1.elf")"
test "$(wc -c < "$TMP/o1.elf")" -lt "$(wc -c < "$TMP/o0.elf")"
test "$(wc -c < "$TMP/o3.elf")" -le "$(wc -c < "$TMP/o2.elf")"
./virelc --target arm64-virt-runtime tests/fixtures/optimization/kernel.vir -o "$TMP/repeat.elf" --opt-level 3
cmp "$TMP/repeat.elf" "$TMP/o3.elf"
./virelc --target arm64-virt-runtime tests/fixtures/optimization/kernel.vir -o "$TMP/zero.elf" --opt-budget 0
cmp "$TMP/zero.elf" "$TMP/o0.elf"
./virelc --target arm64-virt-runtime tests/fixtures/optimization/kernel.vir -o "$TMP/again.elf"
cmp "$TMP/again.elf" "$TMP/o2.elf"
./virelc --target arm64-virt-runtime tests/fixtures/optimization/kernel.vir -o "$TMP/budget.elf" --opt-budget 1
python3 tests/check_elf.py "$TMP/budget.elf" "$expected"
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    for level in 0 2; do
        ./virelc --target arm64-virt-runtime "$TMP/trap.vir" -o "$TMP/trap.elf" --opt-level "$level"
        python3 tests/check_elf.py "$TMP/trap.elf" "$2"
    done
}
trapcase 'x=1/0; y=x*1' 'Virel trap: integer, division or stack safety violation'
trapcase 'class C { x=1 }; a=new C(); a.destroy(); y=a.x**2' 'Virel trap: destroyed object reference'
trapcase 'a=[1]; x=a[9]+0' 'Virel trap: collection bounds or heap capacity violation'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"; shift
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf" "$@"; then
        echo 'Invalid optimized program accepted' >&2; exit 1
    fi
}
reject 'a=true; b=a*1'
reject 'a=missing+0'
reject 'a=1' --opt-level 4
reject 'a=1' --opt-budget -1
reject 'a=1' --opt-budget 1000001
echo 'Optimization rules and DAG suite passed.'
