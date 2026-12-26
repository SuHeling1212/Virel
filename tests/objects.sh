#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime examples/objects/kernel.vir -o "$TMP/objects.elf"
python3 tests/check_elf.py "$TMP/objects.elf" "$(python3 tests/object_expected.py)"
./virelc --target arm64-virt-runtime examples/objects/kernel.vir -o "$TMP/again.elf"
cmp "$TMP/objects.elf" "$TMP/again.elf"
checktrap() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    ./virelc --target arm64-virt-runtime "$TMP/trap.vir" -o "$TMP/trap.elf"
    python3 tests/check_elf.py "$TMP/trap.elf" 'Virel trap: destroyed object reference'
}
checktrap 'class C { x=1 }; a=new C(); b=a; a.destroy(); io.println(b.x)'
checktrap 'class C { x=1 }; a=new C(); a.destroy(); a.x=2'
checktrap 'class C { x=1 }; a=new C(); a.destroy(); a.x++'
checktrap 'class C { func f() {} }; a=new C(); a.destroy(); a.f()'
checktrap 'class C { x=1 }; a=new C(); a.destroy(); io.println(a)'
checktrap 'class C { x=1; func kill() { this.destroy(); return 2 } }; a=new C(); a.x=a.kill()'
checktrap 'class C { func kill() { this.destroy(); return 1 }; func f(n) {} }; a=new C(); a.f(a.kill())'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf" > "$TMP/diagnostic" 2>&1; then
        echo 'Invalid object program accepted' >&2; exit 1
    fi
    cat "$TMP/diagnostic"
    grep -F "$2" "$TMP/diagnostic" >/dev/null
    test ! -e "$TMP/bad.elf"
}
reject 'class C { private x=1 }; a=new C(); io.println(a.x)' 'private field'
reject 'class C { private x=1 }; a=new C(); a.x=2' 'private field'
reject 'class C { private func f() {} }; a=new C(); a.f()' 'private method'
reject 'class C { private init() {} }; a=new C()' 'private constructor'
reject 'class C { x=1 }; a=new C(); a.x=true' 'expected INT'
reject 'class C { x=1 }; a=new C(); io.println(a.missing)' 'unknown field'
reject 'class C {}; a=new C(); a.missing()' 'unknown method'
reject 'class C { init(n) {} }; a=new C()' 'no matching constructor'
reject 'class C { init() { return 1 } }; a=new C()' 'constructor must not return'
reject 'class C { func destroy() {} }' 'reserved lifecycle method'
reject 'class C { x=1; x=2 }' 'duplicate field'
reject 'class C { func f() {}; func f() {} }' 'duplicate method'
reject 'class C { func f() { this=new C() } }; c=new C(); c.f()' 'cannot rebind this'
reject 'class C { c=new C() }' 'cyclic object field default'
reject 'class A { b=new B() }; class B { a=new A() }' 'cyclic object field default'
reject 'class C {}; class D {}; a=new C(); a=new D()' 'inconsistent type'
reject 'class C {}; a=new C(); io.println(a.destroy())' 'does not produce a resolved value'
reject 'class A {}; class B extends A {}' 'inheritance not implemented'
# Verify bounded representations of long fields and deep acyclic objects.
python3 - "$TMP/bounded.vir" <<'PYTEST'
from pathlib import Path
import sys
Path(sys.argv[1]).write_text('class C { values=[0]; text="" }; c=new C(); c.values=array.fill(257,1); c.text="'+'x'*257+'"; io.println(c)')
PYTEST
./virelc --target arm64-virt-runtime "$TMP/bounded.vir" -o "$TMP/bounded.elf"
python3 tests/check_elf.py "$TMP/bounded.elf" "$(python3 -c 'print("C { values: ["+", ".join(["1"]*256)+", ...], text: "+chr(34)+("x"*256)+"..."+chr(34)+" }")')"
python3 - "$TMP/depth.vir" <<'PYTEST'
from pathlib import Path
import sys
s=['class C0 { value=0 }']
s += [f'class C{i} {{ child=new C{i-1}() }}' for i in range(1,10)]
s += ['x=new C9(); io.println(x)']
Path(sys.argv[1]).write_text("\n".join(s))
PYTEST
./virelc --target arm64-virt-runtime "$TMP/depth.vir" -o "$TMP/depth.elf"
python3 tests/check_elf.py "$TMP/depth.elf" "$(python3 -c 'print("".join("C%d { child: "%i for i in range(9,1,-1))+"<max depth>"+" }"*8)')"
echo 'P3d native object suite passed.'
