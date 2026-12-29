#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes "${3:-16384}"
    VIREL_TRACE_STEPS=8000000 python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/core/kernel.vir "$(python3 tests/core_expected.py)"
expected=$(python3 tests/core_cases.py "$TMP/random.vir")
check "$TMP/random.vir" "$expected" 65536
cat > "$TMP/pressure.vir" <<'VIR'
i=0
while i<35 {
    x=number("98765432109876543210987654321/7")
    y=math.sqrt(49/81)
    z=math.sum([x,-x,y])
    scratch=array.fill(80,i)
    i++
}
io.println(z)
VIR
# definite initialization before while
sed -i '1i z=0' "$TMP/pressure.vir"
check "$TMP/pressure.vir" '7/9' 4096
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "$2"
}
trapcase 'assert(false)' 'Virel trap: assertion failed'
for value in '' 'abc' '1.' '.1' '1/0' '1/2/3' '1e3' ' 1' '1.0/2' '-'; do
    trapcase "x=number(\"$value\")" 'Virel trap: invalid numeric string'
done
trapcase 'x=math.sqrt(2)' 'Virel trap: square root requires a nonnegative exact rational square'
trapcase 'x=math.sqrt(-1)' 'Virel trap: square root requires a nonnegative exact rational square'
trapcase 'x=math.sqrt(4/3)' 'Virel trap: square root requires a nonnegative exact rational square'
trapcase 'x=math.gcd(1/2,3)' 'Virel trap: integer, division or stack safety violation'
trapcase 'x=math.gcd(1/2,0)' 'Virel trap: integer, division or stack safety violation'
trapcase 'x=math.lcm(0,1/2)' 'Virel trap: integer, division or stack safety violation'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then exit 1; fi
}
reject 'x=number([1])'
reject 'x=boolean({})'
reject 'x=is(1,1)'
reject 'assert(1)'
reject 'x=assert(true)'
reject 'x=math.abs("a")'
reject 'x=math.sum([true])'
reject 'x=intrinsic.quotient(-1)'
reject 'x=intrinsic.isqrt(1/2)'
reject 'x=math.max(1)'
echo 'Core builtins suite passed.'
