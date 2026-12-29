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
check tests/fixtures/text-library/kernel.vir "$(python3 tests/text_library_expected.py)"
# Command substitution strips trailing newlines, but the expected script uses literal \n separators.
expected=$(python3 tests/text_library_cases.py "$TMP/random.vir")
check "$TMP/random.vir" "$expected" 65536
cat > "$TMP/pressure.vir" <<'VIR'
s="中😀--文----"
v=s
i=0
while i<100 {
    v=string.decode(string.encode(string.join(string.split(s,"--"),"--")))
    scratch=array.fill(80,i)
    i++
}
io.println(v==s)
VIR
check "$TMP/pressure.vir" 'true' 4096
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "${2:-Virel trap: invalid UTF-8 byte sequence}"
}
for bytes in '[128]' '[192,128]' '[193,191]' '[194]' '[194,127]' '[224,128,128]' '[237,160,128]' '[240,128,128,128]' '[244,144,128,128]' '[245,128,128,128]' '[255]' '[256]' '[-1]' '[1/2]'; do
    trapcase "x=string.decode($bytes)"
done
trapcase 'x=string.split("abc","")' 'Virel trap: empty string delimiter'
trapcase 'x=string.replace("abc","","x")' 'Virel trap: empty string delimiter'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then exit 1; fi
}
reject 'x=string.encode(1)'
reject 'x=string.decode([true])'
reject 'x=string.join([1],",")'
reject 'x=string.split("a",1)'
reject 'x=string.replace("a","b")'
reject 'x=string.upper([1])'
echo 'Text library suite passed.'
