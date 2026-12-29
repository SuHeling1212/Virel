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
check tests/fixtures/gc/kernel.vir '99\n123\n7\nfalse\nBox\nfalse'
cat > "$TMP/stale.vir" <<'VIR'
class Box { x=7 }
a=new Box()
b=a
a.destroy()
i=0
while i<50 { scratch=array.fill(90,i); i++ }
io.println(b.x)
VIR
check "$TMP/stale.vir" 'Virel trap: destroyed object reference'
cat > "$TMP/exhaustion.vir" <<'VIR'
a=array.fill(509,7)
io.println(a[508])
b=[]
VIR
check "$TMP/exhaustion.vir" '7\nVirel trap: collection bounds or heap capacity violation'
cat > "$TMP/temporaries.vir" <<'VIR'
func work(n) {
    i=0
    while i<10 { temp=array.fill(70,i); i++ }
    return n
}
a=[1,2,3]
b=a
i=0
s="abc"
while i<6 {
    a[0]=work(i)
    s="abc"+string(work(i))
    i++
}
io.println(a)
io.println(b)
io.println(s)
VIR
check "$TMP/temporaries.vir" '[5, 2, 3]\n[1, 2, 3]\nabc5'
# A numeric value equal to an interior address must not be interpreted as metadata.
cat > "$TMP/interior.vir" <<'VIR'
a=array.fill(70,1107296280)
b=[]
i=0
while i<50 { b=array.fill(70,i); i++ }
io.println(a[0])
io.println(b[0])
VIR
check "$TMP/interior.vir" '1107296280\n49'
for bytes in 0 1023 1025 16777224 bogus; do
    if ./virelc --target arm64-virt-runtime tests/fixtures/gc/kernel.vir -o "$TMP/invalid.elf" --heap-bytes "$bytes"; then
        echo "Invalid heap size accepted: $bytes" >&2; exit 1
    fi
    test ! -e "$TMP/invalid.elf"
done
echo 'Automatic heap reclamation suite passed (independent instruction tracer).'
