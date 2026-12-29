#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes 4096
    python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/typed-arrays/kernel.vir "$(python3 tests/typed_array_expected.py)"
cat > "$TMP/cycle.vir" <<'VIR'
class Base {}
class Holder { members=[new Base()] }
class Linked extends Base { h=new Holder() }
func create(n) {
    x=new Linked()
    x.h.members[0]=x
    return n
}
x=new Linked()
x.h.members[0]=x
i=0
while i<60 { create(i); i++ }
io.println(x)
VIR
check "$TMP/cycle.vir" 'Linked { h: Holder { members: [<cycle>] } }'
cat > "$TMP/order.vir" <<'VIR'
class Box { n=0; a=[[1,2]]; func index() { this.n++; return 0 }; func value() { this.n++; return 8 } }
x=new Box()
x.a[x.index()][x.index()]=x.value()
io.println(x.a)
io.println(x.n)
b=array.fill(0,"")
io.println(b)
io.println(b==array.fill(0,"a"))
VIR
check "$TMP/order.vir" '[[8, 2]]\n3\n[]\ntrue'
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "$2"
}
trapcase 'a=[[1]]; a[1][0]=2' 'Virel trap: collection bounds or heap capacity violation'
trapcase 'a=[[1]]; a[0][1]=2' 'Virel trap: collection bounds or heap capacity violation'
trapcase 'class X { a=[1]; func die() { this.destroy(); return 7 } }; x=new X(); x.a[0]=x.die()' 'Virel trap: destroyed object reference'
trapcase 'class X { v=1 }; x=new X(); a=[x]; x.destroy(); io.println(a[0].v)' 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then
        echo 'Invalid typed array source accepted' >&2; exit 1
    fi
    test ! -e "$TMP/bad.elf"
}
reject 'a=[1,"a"]'
reject 'a=[[1],["a"]]'
reject 'a=[true]; a[0]=1'
reject 'a=[[1]]; a[0]=[true]'
reject 'a=["a"]; a[0][0]="b"'
reject 'a=[1]; io.println(a==[true])'
reject 'a=[[1]]; a[0][0]+="a"'
reject 'class X { private a=[[1]] }; x=new X(); x.a[0][0]=2'
reject 'class X {}; a=[new X()]; a[0]=1'
reject 'func f() {}; a=[f()]'
reject 'class X { a=[new X()] }; x=new X()'
echo 'Generalized typed array suite passed.'
