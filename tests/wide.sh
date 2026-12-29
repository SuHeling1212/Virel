#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes "${3:-16384}"
    python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/numbers/wide.vir "$(python3 tests/wide_expected.py)"
expected=$(python3 tests/wide_cases.py "$TMP/random.vir")
check "$TMP/random.vir" "$expected" 16384
cat > "$TMP/pressure.vir" <<'VIR'
class Box { value=340282366920938463463374607431768211455 }
func build(x) { return x*x }
n=new Box()
a=[n.value,n.value+1]
m={"v":n.value}
i=0
while i<30 {
    scratch=build(a[0]+i)
    s=string(scratch)
    i++
}
io.println(a)
io.println(m)
io.println(n)
io.println(a[1]-a[0])
io.println([a[1]]==[n.value+1])
VIR
check "$TMP/pressure.vir" '[340282366920938463463374607431768211455, 340282366920938463463374607431768211456]\n{"v": 340282366920938463463374607431768211455}\nBox { value: 340282366920938463463374607431768211455 }\n1\ntrue' 4096
printf '%s\n' 'a=[1]; i=18446744073709551616; io.println(a[i])' > "$TMP/bad.vir"
check "$TMP/bad.vir" 'Virel trap: collection bounds or heap capacity violation'
printf '%s\n' 'i=18446744073709551616; io.println(string.fromCodePoint(i))' > "$TMP/bad.vir"
check "$TMP/bad.vir" 'Virel trap: invalid Unicode scalar'
echo 'Arbitrary precision integer add/subtract/multiply suite passed.'
