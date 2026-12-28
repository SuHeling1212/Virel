#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/test.vir" <<'VIR'
func branch(n,x) {
    i=0
    while i<n {
        if x>i { x=x-1 } else { x=x+1 }
        i++
    }
    return x
}
k=0
while k<4 {
    start=Timer.interrupts()
    Timer.arm(62500)
    x=branch(200000,1)
    io.println(x)
    io.println(Timer.interrupts()>start)
    k++
}
VIR
for level in 2 3; do
    ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/test" --mmu on --allow-hardware timer --opt-level "$level"
    VIREL_QEMU_MACHINE=virt,gic-version=3 run_image "$tmp/test" '199999\ntrue\n199999\ntrue\n199999\ntrue\n199999\ntrue'
done
