#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
cat > "$t/vector.vir" <<'VIR'
func v(i,n) {
    a=array.fill(7,4)
    b=array.fill(7,8)
    while i<n {
        a[i]=(i*7+2)%16
        b[i]=(i*5+1)%8
        i++
    }
    io.println(i)
    io.println(a)
    snapshot=b
    b[6]=35
    io.println(snapshot)
    io.println(b)
}
v(1,6)
v(7,7)
v(0,6)
VIR
for mode in on off; do
    ./virelc --target arm64-virt-runtime "$t/vector.vir" -o "$t/out" --mmu on --opt-level 3 --neon "$mode"
    run_image "$t/out" '6\n[4, 9, 0, 7, 14, 5, 4]\n[8, 6, 3, 0, 5, 2, 8]\n[8, 6, 3, 0, 5, 2, 35]\n7\n[4, 4, 4, 4, 4, 4, 4]\n[8, 8, 8, 8, 8, 8, 8]\n[8, 8, 8, 8, 8, 8, 35]\n6\n[2, 9, 0, 7, 14, 5, 4]\n[1, 6, 3, 0, 5, 2, 8]\n[1, 6, 3, 0, 5, 2, 35]'
done
if ./virelc --target arm64-virt-runtime "$t/vector.vir" -o "$t/bad" --neon on; then exit 1; fi
cat > "$t/affine.vir" <<'VIR'
a=array.fill(6,0); b=array.fill(6,0); i=1
while i<6 { a[i]=i*3; b[i]=(i+5)%8; i++ }
io.println(a); io.println(b)
VIR
for mode in on off; do
    ./virelc --target arm64-virt-runtime "$t/affine.vir" -o "$t/affine" --mmu on --opt-level 3 --neon "$mode"
    run_image "$t/affine" '[0, 3, 6, 9, 12, 15]\n[0, 6, 7, 0, 1, 2]'
done
