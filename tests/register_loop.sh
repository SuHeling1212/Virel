#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
cat >"$t/loops.vir" <<'VIR'
func sum(a,n) {
    i=0; s=0
    while i<n { s=s+a[i]; i++ }
    return s
}
io.println(sum([1,2,3,4],4))
io.println(sum([7,3,1/2,9],4))
io.println(sum([7,3,-9,9],4))
io.println(sum([1,2,1073741823,4],4))
io.println(sum([1,2,3,4],0))
io.println(sum([1,2,3,4],3/2))
func fill(n) {
    a=array.fill(8,0)
    b=array.fill(8,0)
    i=0
    while i<n {
        a[i]=(i*3+7)%5
        b[i]=(i*5+11)%8
        i++
    }
    io.println(a);io.println(b)
}
fill(8)
func increase(n) {
    i=0; x=1
    while i<n { x=x*2; i++ }
    return x
}
io.println(increase(80))
VIR
for lev in 0 2 3; do
    ./virelc --target arm64-virt-runtime "$t/loops.vir" -o "$t/elf" --opt-level "$lev"
    run_image "$t/elf" '10\n39/2\n10\n1073741830\n0\n3\n[2, 0, 3, 1, 4, 2, 0, 3]\n[3, 0, 5, 2, 7, 4, 1, 6]\n1208925819614629174706176'
done
for expr in 'a[i-1]' 'a[i+1]' 'a[i]'; do
    echo "a=[1,2,3]; i=0; s=0; while i<=3 { s=s+$expr; i++ }; io.println(s)" >"$t/oob.vir"
    for lev in 2 3; do
        ./virelc --target arm64-virt-runtime "$t/oob.vir" -o "$t/oob" --opt-level "$lev"
        run_image "$t/oob" 'Virel trap: collection bounds or heap capacity violation'
    done
done
for test in 'i<=#a' 'i<#b'; do
    echo "a=[1,2,3]; b=[1,2,3,4]; i=0; s=0; while $test { s=s+a[i]; i++ }; io.println(s)" >"$t/length.vir"
    for lev in 2 3; do
        ./virelc --target arm64-virt-runtime "$t/length.vir" -o "$t/length" --opt-level "$lev"
        run_image "$t/length" 'Virel trap: collection bounds or heap capacity violation'
    done
done
