#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
check() {
    for level in 2 3; do
        ./virelc --target arm64-virt-runtime "$1" -o "$tmp/$level" --opt-level "$level" >"$tmp/$level.log"
        python3 tests/check_elf.py "$tmp/$level" "$2"
    done
}
check tests/fixtures/scalar/kernel.vir '50\n2'
grep 'eliminated=4, specialized=1, scalar fields=1' "$tmp/3.log"
test "$(wc -c <"$tmp/3")" -lt "$(wc -c <"$tmp/2")"
./virelc --target arm64-virt-runtime tests/fixtures/scalar/kernel.vir -o "$tmp/zero" --opt-level 3 --opt-budget 0
python3 tests/check_elf.py "$tmp/zero" '50\n2'
echo 'func f(x) { io.println(x); return x }; a=3; b=f(a); a++; io.println(a); x=1/0' >"$tmp/t.vir"
check "$tmp/t.vir" '3\n4\nVirel trap: integer, division or stack safety violation'
echo 'a=2; if true { a=4 }; b=a*a; io.println(b); c=4611686018427387903; io.println(c+1)' >"$tmp/t.vir"
check "$tmp/t.vir" '16\n4611686018427387904'
echo 'a=3; a=true; a=5' >"$tmp/t.vir"
if ./virelc --target arm64-virt-runtime "$tmp/t.vir" -o "$tmp/bad" --opt-level 3; then exit 1; fi
echo 'class C { x=2; init() { io.println(9); this.x=5 } }; io.println(new C().x)' >"$tmp/t.vir"
check "$tmp/t.vir" '9\n5'
