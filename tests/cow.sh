#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
cat > "$t/test.vir" <<'VIR'
class Box { data=[0] }
func mutate(a) { a[0]=77; a[1]=3; return a }
func publish(b,a) { b.data=a; return 42 }
a=array.fill(2,1)
b=new Box()
a[0]=publish(b,a)
io.println(b.data)
io.println(a)
old=a
a[1]=8
io.println(old)
io.println(mutate(a))
io.println(a)
i=0
while i<500 {
    if i==100 { old=a }
    a[0]=i
    i++
}
io.println(old)
io.println(a)
m=[a,a]
m[0][1]=19
io.println(m)
io.println(a)
VIR
for opt in 0 2 3; do
    ./virelc --target arm64-virt-runtime "$t/test.vir" -o "$t/test" --opt-level "$opt" --heap-bytes 4096
    run_image "$t/test" '[1, 1]\n[42, 1]\n[42, 1]\n[77, 3]\n[42, 8]\n[99, 8]\n[499, 8]\n[[499, 19], [499, 8]]\n[499, 8]'
done
# An invalid index must trap before the RHS has a chance to print.
echo 'func rhs() { io.println("unexpected"); return 8 }; a=array.fill(2,0); a[2]=rhs()' > "$t/bounds.vir"
./virelc --target arm64-virt-runtime "$t/bounds.vir" -o "$t/check" --opt-level 3
run_image "$t/check" 'Virel trap: collection bounds or heap capacity violation'
