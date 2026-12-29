#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/generics/kernel.vir -o "$TMP/generics.elf"
python3 tests/check_elf.py "$TMP/generics.elf" '[1, 2]\n[8, 2]\n9\ntrue\ntrue\nfalse\nnot early\n[1, 2]\n17'
./virelc --target arm64-virt-runtime tests/fixtures/generics/kernel.vir -o "$TMP/again.elf"
cmp "$TMP/generics.elf" "$TMP/again.elf"
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf" > "$TMP/diagnostic" 2>&1; then
        echo 'Invalid specialization accepted' >&2; exit 1
    fi
    cat "$TMP/diagnostic"
    grep -F "$2" "$TMP/diagnostic" >/dev/null
    test ! -e "$TMP/bad.elf"
}
reject 'func f(x) { if x { return 1 } else { return false } }; io.println(f(true))' 'inconsistent return types'
reject 'func f(x) { return x+1 }; io.println(f(true))' 'expected INT'
reject 'func f(x) { return x[0] }; io.println(f(1))' 'expected ARRAY'
reject 'func f() { return f() }; io.println(f())' 'cannot infer return type'
reject 'func f() { return g() }; func g() { return f() }; io.println(f())' 'cannot infer return type'
reject 'func f(x) { if x { return 1 } }; io.println(f(true))' 'lacks explicit value return'
reject 'func f(x) { if x { return 1 }; return }; f(true)' 'inconsistent return types'
reject 'func f() {}; a=f()' 'cannot bind a void result'
reject 'func f() {}; io.println(f())' 'does not produce a resolved value'
reject 'func f() {}; func g(a) { return a }; g(f())' 'void result'
reject 'func f() {}; func g() { return f() }; g()' 'cannot return a void expression'
reject 'func f(a,a) {}' 'duplicate parameter'
reject 'func f() { missing() }' 'unresolved runtime function'
reject 'func f() {}; io.println(f()==f())' 'does not produce a resolved value'
# Exhaust the concrete specialization budget using 513 distinct seven-argument shapes.
python3 - "$TMP/budget.vir" <<'PY'
from itertools import product,islice
from pathlib import Path
p=Path(__import__("sys").argv[1])
p.write_text("func g(a,b,c,d,e,f,g) {}\n"+"\n".join("g("+",".join(args)+")" for args in islice(product(("1","true","[]"),repeat=7),513)))
PY
if ./virelc --target arm64-virt-runtime "$TMP/budget.vir" -o "$TMP/budget.elf" > "$TMP/diagnostic" 2>&1; then
    echo 'Specialization budget not enforced' >&2; exit 1
fi
grep -F 'specialization budget exceeded' "$TMP/diagnostic"
test ! -e "$TMP/budget.elf"
echo 'P3b inferred function suite passed.'
