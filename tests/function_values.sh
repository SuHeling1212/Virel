#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes "${3:-16384}"
    VIREL_TRACE_STEPS=4000000 python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/functions/kernel.vir "$(python3 tests/function_values_expected.py)"
cat > "$TMP/pressure.vir" <<'VIR'
class Box {
    value=1
}
func bump(b) { b.value++; return b }
func keep(b) { return b.value>10 }
func apply(f,a) { return array.map(a,f) }
b=new Box()
a=[b]
v=a
i=0
while i<100 {
    v=apply(bump,a)
    v=array.filter(v,keep)
    scratch=array.fill(80,i)
    i++
}
io.println(b.value)
io.println(v[0]==b)
VIR
check "$TMP/pressure.vir" '101\ntrue' 4096
printf '%s\n' 'class C { x=1 }; func access(a) { return a.x }; c=new C(); c.destroy(); io.println(array.map([c],access))' > "$TMP/trap.vir"
check "$TMP/trap.vir" 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then exit 1; fi
}
reject 'func f() { return 1 }; func f(x) { return x }; a=f'
reject 'func f(x) { return x }; a=function(f,0)'
reject 'func f(x) { return x }; a=f; a()'
reject 'a=1; a()'
reject 'func f(x) { return x }; func g(x,y) { return x }; a=f; a=g'
reject 'func f(x) { return x }; a=array.filter([1],f)'
reject 'func f(x) {}; a=array.map([1],f)'
reject 'a=array.map([1],2)'
reject 'func f(x,y) { return x+y }; a=array.map([1],f)'
reject 'namespace N { private func f(x) { return x } }; a=N.f'
echo 'Function values and higher-order array suite passed.'
