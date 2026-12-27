#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
check(){
    for level in 0 3; do
        ./virelc --target arm64-virt-runtime "$1" -o "$tmp/$level" --opt-level "$level" >"$tmp/log"
        python3 tests/check_elf.py "$tmp/$level" "$2"
    done
}
check examples/escape/kernel.vir '42\nPoint { x: 7, y: 0 }'
grep 'scalar objects=1' "$tmp/log"
test "$(wc -c < "$tmp/3")" -lt "$(wc -c < "$tmp/0")"
echo 'class P { x=1 }; func set(p) { p.x=8 }; p=new P(); set(p); io.println(p.x); a=[p]; a[0].destroy(); io.println(p.x)' > "$tmp/a.vir"
check "$tmp/a.vir" '8\nVirel trap: destroyed object reference'
echo 'class P { x=1 }; func read(p) { return p.x }; p=new P(); f=bind(read,p); p.x=6; io.println(f())' > "$tmp/b.vir"
check "$tmp/b.vir" '6'
echo 'class P { x=1; init() { io.println("init") } }; p=new P(); io.println(p.x)' > "$tmp/c.vir"
check "$tmp/c.vir" 'init\n1'
