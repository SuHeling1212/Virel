#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/string-kernel.vir -o "$TMP/strings.elf"
python3 tests/check_elf.py "$TMP/strings.elf" "$(python3 tests/string_expected.py)"
checktrap() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    ./virelc --target arm64-virt-runtime "$TMP/trap.vir" -o "$TMP/trap.elf"
    python3 tests/check_elf.py "$TMP/trap.elf" "$2"
}
mem='Virel trap: collection bounds or heap capacity violation'
unicode='Virel trap: invalid Unicode scalar'
checktrap 's="a"; io.println(s[-1])' "$mem"
checktrap 's="a"; io.println(s[1])' "$mem"
checktrap 's="a"; io.println(string.slice(s,1,0))' "$mem"
checktrap 's="a"; io.println(string.slice(s,-1,1))' "$mem"
checktrap 's="a"; io.println(string.slice(s,0,2))' "$mem"
checktrap 's="a"; io.println(string.codePointAt(s,1))' "$mem"
checktrap 'io.println(string.fromCodePoint(-1))' "$unicode"
checktrap 'io.println(string.fromCodePoint(55296))' "$unicode"
checktrap 'io.println(string.fromCodePoint(57343))' "$unicode"
checktrap 'io.println(string.fromCodePoint(1114112))' "$unicode"
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then
        echo 'Invalid string expression accepted' >&2; exit 1
    fi
    test ! -e "$TMP/bad.elf"
}
reject 's="a"; s[0]="b"'
reject 's="a"; io.println(s-1)'
reject 's="a"; io.println(s==1)'
reject 'io.println("a"==1)'
reject 's="a"; io.println(s[true])'
reject 's="a"; io.println(string.slice(s,0,true))'
reject 'io.println(string.fromCodePoint(true))'
reject 'io.println(string.length([1]))'
reject 'io.println(string([1]))'
reject 'io.println(string.contains("x",1))'
reject 's="a"; s=1'
reject 'func string(x) { return x }'
# A NUL is a valid scalar and is printed, not treated as a C string terminator.
printf '%s\n' 's="a\0b"; io.println(s)' > "$TMP/nul.vir"
./virelc --target arm64-virt-runtime "$TMP/nul.vir" -o "$TMP/nul.elf"
python3 -B - "$TMP/nul.elf" <<'PY'
from sys import argv,path
path.insert(0,"tests")
from check_elf import trace
assert trace(argv[1]) == b'a\x00b\r\n'
PY
echo 'P3c Unicode string suite passed.'
