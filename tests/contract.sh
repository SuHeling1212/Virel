#!/bin/sh
# P10 source compatibility across optimization levels.
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/contract.vir" <<'VIR'
class Counter {
    value=0
    private func bump() { this.value++ }
    public func next() { this.bump(); return this.value }
    func reset() { this.value=0 }
}
class Account { counter=new Counter() }
owner=new Account()
view=owner.readOnly()
io.println(view.counter.next())
io.println(owner.counter.value)
owner.counter.reset()
io.println(view.counter.value)
a=[1,2,3]; old=a
i=0
while (i<3) { a[i]=i+7; i=i+2 }
io.println(old); io.println(a)
m={"x":old}; snapshot=m
m["x"]=a
io.println(snapshot["x"])
s="猫🪐"; io.println(#s)
io.println(18446744073709551616*18446744073709551616)
io.println(1/3+1/6)
VIR
for level in 0 1 2 3; do
    ./virelc --target arm64-virt-runtime "$tmp/contract.vir" -o "$tmp/image" --opt-level "$level" --mmu on
    run_image "$tmp/image" '1\n1\n0\n[1, 2, 3]\n[7, 2, 9]\n[1, 2, 3]\n2\n340282366920938463463374607431768211456\n1/2'
done
