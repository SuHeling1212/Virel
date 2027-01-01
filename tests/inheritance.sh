#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/inheritance/kernel.vir -o "$TMP/inheritance.elf"
python3 tests/check_elf.py "$TMP/inheritance.elf" "$(python3 tests/inheritance_expected.py)"
./virelc --target arm64-virt-runtime tests/fixtures/inheritance/kernel.vir -o "$TMP/again.elf"
cmp "$TMP/inheritance.elf" "$TMP/again.elf"
printf '%s\n' 'class A { func f() {} }; class B extends A {}; a=new A(); b=new B(); a=b; b.destroy(); a.f()' > "$TMP/stale.vir"
./virelc --target arm64-virt-runtime "$TMP/stale.vir" -o "$TMP/stale.elf"
python3 tests/check_elf.py "$TMP/stale.elf" 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf" > "$TMP/diagnostic" 2>&1; then
        echo 'Invalid inheritance program accepted' >&2; exit 1
    fi
    cat "$TMP/diagnostic"
    grep -F "$2" "$TMP/diagnostic" >/dev/null
    test ! -e "$TMP/bad.elf"
}
reject 'class A extends A {}' 'cyclic inheritance'
reject 'class A extends B {}; class B extends A {}' 'cyclic inheritance'
reject 'class A { x=0 }; class B extends A { x=1 }' 'inherited field shadowing'
reject 'class A { private x=1 }; class B extends A { func f() { return this.x } }; b=new B(); b.f()' 'private field'
reject 'class A { private x=1 }; class B extends A { func f() { return super.x } }; b=new B(); b.f()' 'private field'
reject 'class A { private func f() {} }; class B extends A { func f() {} }' 'cannot override private'
reject 'class A { func f() {} }; class B extends A { private func f() {} }' 'reduce visibility'
reject 'class A { init(x) {} }; class B extends A {}; b=new B()' 'no matching base constructor'
reject 'class A { private init() {} }; class B extends A {}; b=new B()' 'private base constructor'
reject 'class A {}; class B extends A { init() { io.println(1); super() } }; b=new B()' 'first and unique'
reject 'class A {}; class B extends A { init() { super(); super() } }; b=new B()' 'first and unique'
reject 'class A {}; class B extends A { func f() { super() } }' 'only in init'
reject 'class A { init() { super() } }' 'requires a base class'
reject 'class A { func f() { return super.f() } }' 'requires a derived class'
reject 'class A { func f() { return 1 } }; class B extends A { func f() { return true } }; a=new A(); a=new B(); io.println(a.f())' 'incompatible override return type'
reject 'class A {}; class B extends A {}; b=new B(); b=new A()' 'inconsistent type'
reject 'class A {}; class B extends A { x=2 }; a=new A(); a=new B(); io.println(a.x)' 'unknown field'
reject 'class A {}; class B extends A { func f() {} }; a=new A(); a=new B(); a.f()' 'unknown method'
printf '%s\n' 'class A { func make() { return new A() } }; class B extends A { func make() { return new B() } }; a=new A(); a=new B(); io.println(a.make().type())' > "$TMP/covariant.vir"
./virelc --target arm64-virt-runtime "$TMP/covariant.vir" -o "$TMP/covariant.elf"
python3 tests/check_elf.py "$TMP/covariant.elf" 'B'
printf '%s\n' 'class A { x=1; init() { this.x=3 } }; class B extends A { y=2; init() { this.y=this.x+1 } }; b=new B(); io.println(b.y)' > "$TMP/implicit.vir"
./virelc --target arm64-virt-runtime "$TMP/implicit.vir" -o "$TMP/implicit.elf"
python3 tests/check_elf.py "$TMP/implicit.elf" '4'
./virelc --target arm64-virt-runtime tests/fixtures/dot_root/kernel.vir -o "$TMP/dot-root.elf"
python3 tests/check_elf.py "$TMP/dot-root.elf" '.\nnode\nTerminal\nterminal\nText\ntext'
reject 'class A {}; class . extends A {}' 'root class cannot extend'
reject 'namespace x { class . {} }' 'root class must be declared at module scope'
echo 'P3e inheritance and dispatch suite passed.'
