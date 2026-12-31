#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
d=tests/fixtures/tasks
build(){
 ./virelc --target arm64-virt-runtime "$1" -o "$t/main" --mmu on --allow-hardware timer --opt-level 3 --task-a "$2" --task-b "$3"
}
export VIREL_QEMU_MACHINE=virt,gic-version=3
build "$d/kernel.vir" "$d/a.vir" "$d/b.vir"
run_image "$t/main" '2\n2\n4\n52\n4\n55\n4\n50\n4\n55\n0\n0\n0\n0'
echo 'while true {}' >"$t/spin.vir"
echo 'io.readKey()' >"$t/fault.vir"
echo 'io.println(CPU.resumeA(62500)); io.println(CPU.resumeB(10000000)); io.println(CPU.value()); io.println(CPU.resumeA(62500)); io.println(CPU.resumeB(10000000))' >"$t/kernel.vir"
build "$t/kernel.vir" "$t/spin.vir" "$t/fault.vir"
run_image "$t/main" '1\n3\n36\n1\n3'
echo 'Timer.arm(1)' >"$t/bad.vir"
if build "$d/kernel.vir" "$t/bad.vir" "$d/b.vir"; then exit 1; fi
echo 'Shared.fetchAdd(511,5); CPU.yield(); Shared.load(511)' >"$t/share.vir"
echo 'Shared.store(511,37); CPU.mapA(); Shared.fence()
io.println(CPU.resumeA(10000000)); io.println(Shared.load(511))
io.println(CPU.resumeB(10000000)); CPU.unmapA(); io.println(CPU.resumeA(10000000))
Shared.store(0,18446744073709551615); io.println(Shared.fetchAdd(0,1)); io.println(Shared.load(0))' >"$t/kernel.vir"
build "$t/kernel.vir" "$t/share.vir" "$t/share.vir"
run_image "$t/main" '2\n42\n3\n3\n18446744073709551615\n0'
./virelc --target arm64-virt-runtime tests/fixtures/irq/device.vir -o "$t/uart" --mmu on --allow-hardware timer,uart0
python3 - "$t/uart" <<'PY'
import subprocess,sys,signal
p=subprocess.Popen(['qemu-system-aarch64','-machine','virt,gic-version=3','-nodefaults','-cpu','cortex-a57','-display','none','-serial','stdio','-kernel',sys.argv[1]],stdin=subprocess.PIPE,stdout=subprocess.PIPE)
try:
    signal.alarm(10)
    assert p.stdout.readline()==b'27\r\n'
    p.stdin.write(b'X')
    p.stdin.flush()
    assert p.stdout.readline()==b'33\r\n'
    assert p.stdout.readline()==b'X\r\n'
finally:
    p.kill()
    p.wait()
PY
for bad in 'func unused() { Shared.load(false) }' 'CPU.resumeA(null)' 'Shared.store(1,"x")' 'CPU.mapB(1)' 'CPU.yield()'; do
    echo "$bad" >"$t/bad.vir"
    if build "$t/bad.vir" "$d/a.vir" "$d/b.vir"; then exit 1; fi
done
echo 'Shared.load(512)' >"$t/bounds.vir"
build "$t/bounds.vir" "$d/a.vir" "$d/b.vir"
run_image "$t/main" 'Virel trap: integer, division or stack safety violation'
# Check forward progress, live nested references and flags across repeated IRQs.
cat >"$t/work.vir" <<'VIR'
class Counter { n=0 }
class State { counter=new Counter() }
s=new State()
i=1
while i<=100000 {
    s.counter.n=s.counter.n+i
    i++
}
Shared.store(1,s.counter.n)
VIR
cat >"$t/control.vir" <<'VIR'
CPU.mapA()
event=CPU.resumeA(6250)
io.println(event)
while event==1 {
    event=CPU.resumeA(62500)
}
io.println(event)
io.println(Shared.load(1))
VIR
build "$t/control.vir" "$t/work.vir" "$d/b.vir"
run_image "$t/main" '1\n0\n5000050000'
cat >"$t/dynamic.vir" <<'VIR'
a=CPU.create()
b=CPU.create()
c=CPU.create()
io.println(CPU.create())
io.println(CPU.resume(c,10000000))
io.println(CPU.resume(a,10000000))
io.println(CPU.resume(b,10000000))
io.println(CPU.release(a))
d=CPU.create()
io.println(CPU.resume(a,10000000))
io.println(CPU.release(a))
io.println(CPU.resume(d,10000000))
io.println(CPU.resume(c,10000000))
io.println(CPU.value())
VIR
build "$t/dynamic.vir" "$d/a.vir" "$d/b.vir"
run_image "$t/main" '0\n2\n2\n2\ntrue\n-1\nfalse\n2\n4\n52'
echo 'io.print(Shared.fetchAdd(512,7)); CPU.yield(); Shared.load(512)' >"$t/p.vir"
cat >"$t/pg.vir" <<'VIR'
a=CPU.create()
b=CPU.create()
p=Pages.allocate()
io.println(Pages.map(a,1,p))
io.println(Pages.map(b,1,p))
io.println(Pages.map(a,0,p))
CPU.resume(a,10000000)
io.println(CPU.value())
CPU.resume(b,10000000)
io.println(CPU.value())
io.println(Pages.unmap(a,1))
io.println(Pages.free(p))
io.println(Pages.free(p))
CPU.resume(b,10000000)
io.println(CPU.resume(b,10000000))
VIR
build "$t/pg.vir" "$t/p.vir" "$d/b.vir"
run_image "$t/main" 'true\ntrue\nfalse\n48\n55\ntrue\ntrue\nfalse\n3'
echo 'IRQ.signal(42); io.println(IRQ.wait(42,6250000)); io.println(IRQ.wait(63,62500)); IRQ.signal(63); io.println(IRQ.wait(63,6250000))' >"$t/spi.vir"
./virelc --target arm64-virt-runtime "$t/spi.vir" -o "$t/spi" --mmu on --allow-hardware timer,spi
run_image "$t/spi" '42\n27\n63'
if build "$t/spi.vir" "$d/a.vir" "$d/b.vir"; then exit 1; fi
./virelc --target arm64-virt-runtime tests/fixtures/smp/kernel.vir -o "$t/smp" --mmu on --allow-hardware timer --task-a "$d/a.vir" --worker tests/fixtures/smp/worker.vir --opt-level 3
VIREL_CPUS=2 run_image "$t/smp" 'true\n20000'
VIREL_CPUS=2 run_image "$t/smp" 'true\n20000'
build "$d/objects.vir" "$d/a.vir" "$d/b.vir"
run_image "$t/main" 'true\ntrue\n2\ntrue\ntrue\ntrue\nfalse'
echo 'CPU.request(18446744073709551615); CPU.yield()' >"$t/request.vir"
echo 'a=CPU.create(); io.println(CPU.resume(a,10000000)); io.println(CPU.value()); io.println(CPU.resume(a,10000000))' >"$t/sys.vir"
build "$t/sys.vir" "$t/request.vir" "$d/b.vir"
run_image "$t/main" '5\n18446744073709551615\n2'
if build "$t/request.vir" "$d/a.vir" "$d/b.vir"; then exit 1; fi
echo 'io.print(CPU.invoke(12))' >"$t/ask.vir"
echo 'a=CPU.create(); io.println(CPU.resume(a,10000000)); io.println(CPU.value()); io.println(CPU.resume(a,10000000)); io.println(CPU.reply(a,7)); io.println(CPU.reply(a,8)); io.println(CPU.resume(a,10000000)); io.println(CPU.value())' >"$t/respond.vir"
build "$t/respond.vir" "$t/ask.vir" "$d/b.vir"
run_image "$t/main" '6\n12\n-1\ntrue\nfalse\n4\n55'
echo 'class Box { v=12 }; class Store { func publish(path,x) { assert(path=="Docs.Box"); return x } }; space=new Store(); a=new Box() at space.Docs.Box; io.println(a.v)' >"$t/store.vir"
build "$t/store.vir" "$d/a.vir" "$d/b.vir"
run_image "$t/main" '12'
./virelc --target arm64-virt-runtime "$t/store.vir" -o "$t/main" --mmu on --allow-hardware timer --opt-level 2 --task-a "$d/a.vir"
./virelc --target arm64-el0 "$d/a.vir" -o "$t/user.bin"
./virelc --target arm64-el0 "$d/a.vir" -o "$t/fixed.bin" --heap-mode fixed
test -s "$t/user.bin"
python3 - "$t/main" "$t/fixed.bin" "$t/user.bin" <<'PY'
import sys
from pathlib import Path
kernel,code,elastic=[Path(p).read_bytes() for p in sys.argv[1:]]
assert code in kernel and 0 < len(elastic) <= 2**21 and elastic != code
PY
