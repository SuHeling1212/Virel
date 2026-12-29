#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
check() {
    for level in 0 3; do
        ./virelc --target arm64-virt-runtime "$1" -o "$tmp/$level" --opt-level "$level" >"$tmp/log"
        python3 tests/check_elf.py "$tmp/$level" "$2"
    done
}
check tests/fixtures/flow/kernel.vir '[42, 6]\n[42, 2]'
grep -E 'Flow IR blocks=[1-9].*propagated=[1-9]' "$tmp/log"
test "$(wc -c < "$tmp/3")" -lt "$(wc -c < "$tmp/0")"
cat > "$tmp/mixed.vir" <<'VIR'
func run(flag) {
    if flag { x=3 } else { x=9 }
    z=4
    a=z+2
    while x<10 { x=x+1 }
    return [x*3,a]
}
io.println(run(true))
io.println(run(false))
i=0
for k in [10,20,30] { i=i+k }
io.println(i+1)
for (j=0; j<4; j++) { i=i+1 }
io.println(i+1)
try { i=88; throw "error" } catch err { io.println(i+1) }
io.println(i+2)
VIR
check "$tmp/mixed.vir" '[30, 6]\n[30, 6]\n61\n65\n89\n90'
for budget in 0 1 12 60; do
    ./virelc --target arm64-virt-runtime tests/fixtures/flow/kernel.vir -o "$tmp/b" --opt-level 3 --opt-budget "$budget"
    python3 tests/check_elf.py "$tmp/b" '[42, 6]\n[42, 2]'
done
check tests/fixtures/loops/kernel.vir '5050\n0\n10201/2\n0'
test "$(wc -c < "$tmp/3")" -lt "$(wc -c < "$tmp/0")"
