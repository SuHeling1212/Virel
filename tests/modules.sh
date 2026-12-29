#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/modules/kernel.vir -o "$TMP/modules.elf"
python3 tests/check_elf.py "$TMP/modules.elf" 'console initialized\n3\n42\n7\n6'
mkdir "$TMP/project"
cp tests/fixtures/modules/*.vir "$TMP/project/"
./virelc --target arm64-virt-runtime "$TMP/project/kernel.vir" -o "$TMP/copied.elf"
cmp "$TMP/modules.elf" "$TMP/copied.elf"
P="$TMP/project"
reject() {
    printf '%s\n' "$1" > "$P/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$P/bad.vir" -o "$TMP/bad.elf" > "$TMP/log" 2>&1; then
        echo "Invalid module accepted" >&2; exit 1
    fi
    cat "$TMP/log"
    grep -F "$2" "$TMP/log"
    test ! -e "$TMP/bad.elf"
}
reject 'import "math.vir"; io.println(math.multiply(1, 2))' 'unresolved runtime function'
reject 'namespace a { private func x() { return 1 } }; io.println(a.x())' 'private definition'
reject 'import "missing.vir"' 'cannot read module'
reject 'import "../outside.vir"' 'module path escapes'
reject 'import "/etc/passwd"' 'absolute module path forbidden'
printf 'io.println(1)\n' > "$TMP/outside.vir"
ln -s ../outside.vir "$P/escape.vir"
reject 'import "escape.vir"' 'inside the entry directory'
printf 'import "bad.vir"\n' > "$P/cycle.vir"
reject 'import "cycle.vir"' 'circular module dependency'
printf 'namespace math { func sum(n) { return n } }\n' > "$P/collision.vir"
reject 'import "math.vir"; import "collision.vir"' 'ambiguous imported definition'
reject 'import "console.vir"; io.println(math.sum(1))' 'expected ARRAY, found INT'
printf '%s\n' 'import "console.vir"; io.println(math.sum([1,2]))' > "$P/builtin-fallback.vir"
./virelc --target arm64-virt-runtime "$P/builtin-fallback.vir" -o "$TMP/fallback.elf"
python3 tests/check_elf.py "$TMP/fallback.elf" '3'
reject 'import "math.vir"; math.factor=1' 'cannot assign to constant'
reject 'namespace a { io.println(1) }' 'namespace currently permits declarations only'
echo 'P2c module suite passed.'
