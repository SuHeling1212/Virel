"""Deterministic branch/loop differential test. Run from repository root."""
import os
from pathlib import Path
import random
import signal
import statistics
import subprocess
import tempfile
import time

def reference(x,n):
    for i in range(n):
        if x%2==0:
            x=(x*17+i+3)%65521
        else:
            x=(x*7+i+11)%65521
    return x

C="""
typedef unsigned long long word;
word virel_u64_2_step(word x,word n) {
    for(word i=0;i<n;i++)
        x=(x%2==0 ? x*17+i+3 : x*7+i+11)%65521;
    return x;
}
"""
V="""
func step(x,n) {
    i=0
    while i<n {
        if x%2==0 { x=(x*17+i+3)%65521 }
        else { x=(x*7+i+11)%65521 }
        i++
    }
    return x
}
clock=hardware.register("CNTVCT_EL0")
"""
rng=random.Random(748)
cases=[(0,0),(1,1),(65520,2)]+[(rng.randrange(65521),rng.randrange(100)) for _ in range(61)]
for x,n in cases:
    V+=f"io.println(step({x},{n})); io.println(native.step({x},{n}))\n"
for fn in ['step','native.step']:
    V+=f"""start=clock.read()
result={fn}(101,10000)
ticks=clock.read()-start
io.println(result)
io.println(ticks)
"""

def timeout(*args):
    raise TimeoutError("QEMU did not finish")
signal.signal(signal.SIGALRM,timeout)

def run(image):
    cmd=['qemu-system-aarch64','-machine','virt','-nodefaults','-cpu','cortex-a57',
         '-icount','shift=0,align=off,sleep=off','-smp','1','-m','128M','-display','none',
         '-serial','stdio','-monitor','none','-kernel',image]
    with subprocess.Popen(cmd,stdout=subprocess.PIPE) as proc:
        try:
            signal.alarm(25)
            def read():
                return int(proc.stdout.readline())
            for x,n in cases:
                expected=reference(x,n)
                pair=read(),read()
                if pair!=(expected,expected):
                    raise ValueError((x,n,expected,pair))
            times=[]
            for _ in range(2):
                if read()!=reference(101,10000):
                    raise ValueError("benchmark output mismatch")
                times.append(read())
            return times
        finally:
            signal.alarm(0)
            proc.kill()

with tempfile.TemporaryDirectory() as tmp:
    root=Path(tmp)
    src,obj,entry,image=[root/n for n in ('step.c','step.o','main.vir','main.elf')]
    entry.write_text(V)
    src.write_text(C)
    clang=os.environ.get('VIREL_CLANG')
    compiler=[clang,'--target=aarch64-none-elf','-O3'] if clang else [os.environ.get('VIREL_CROSS_CC','aarch64-linux-gnu-gcc'),'-O2']
    subprocess.run([*compiler,'-c',
                    '-ffreestanding','-mgeneral-regs-only','-fno-asynchronous-unwind-tables',
                    '-fno-unwind-tables','-fno-stack-protector',src,'-o',obj],check=True)
    for level in range(4):
        subprocess.run(['./virelc','--target','arm64-virt-runtime',entry,'-o',image,
                        '--mmu','on','--allow-hardware','counter','--native-object',obj,
                        '--opt-level',str(level)],check=True,timeout=60,stdout=subprocess.DEVNULL)
        ticks=run(image)
        print(f'O{level} 64 cases passed. Guest ticks [Virel, {compiler[0]} {compiler[-1]}]',ticks)
    output=subprocess.check_output(['java','tests/StepOracle.java',*[f'{x},{n}' for x,n in cases]],
                                   text=True,timeout=30)
    results=list(map(int,output.splitlines()))
    assert results[:-3]==[reference(x,n) for x,n in cases]
    assert results[-3]==reference(101,10000)
    print("Java host median/max ns (not guest ticks)",*results[-2:])
    host=[]
    for _ in range(11):
        start=time.perf_counter_ns()
        value=reference(101,10000)
        host.append(time.perf_counter_ns()-start)
        assert value==results[-3]
    print('Python host median/max ns (not guest ticks)',statistics.median(host),max(host))
