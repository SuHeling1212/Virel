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
check tests/fixtures/array-library/kernel.vir "$(python3 tests/array_library_expected.py)"
expected=$(python3 tests/array_library_cases.py "$TMP/random.vir")
check "$TMP/random.vir" "$expected" 65536
cat > "$TMP/pressure.vir" <<'VIR'
a=[5,1,2,4,3]
b=a
i=0
while i<100 {
    b=array.sort(array.reverse(array.append(array.remove(b,0),5)))
    scratch=array.fill(80,i)
    i++
}
io.println(a)
io.println(b)
VIR
check "$TMP/pressure.vir" '[5, 1, 2, 4, 3]\n[5, 5, 5, 5, 5]' 4096
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" 'Virel trap: collection bounds or heap capacity violation'
}
trapcase 'x=array.insert([1],2,3)'
trapcase 'x=array.insert([1],-1,3)'
trapcase 'x=array.remove([],0)'
trapcase 'x=array.remove([1],1)'
trapcase 'x=array.slice([1,2],2,1)'
trapcase 'x=array.slice([1],0,2)'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then exit 1; fi
}
reject 'x=array.append([1],true)'
reject 'x=array.insert([1],"0",2)'
reject 'x=array.remove("a",0)'
reject 'x=array.concat([1],[true])'
reject 'x=array.indexOf([1],"1")'
reject 'x=array.sort(["a","b"])'
reject 'x=array.reverse([1],2)'
echo 'Array library suite passed.'
