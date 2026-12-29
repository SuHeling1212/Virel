"""Compare guest virtual ticks under QEMU icount, not physical CPU time."""
from pathlib import Path
from statistics import median
import subprocess as sp
import tempfile
import signal
import time

def run(image):
    cmd=['qemu-system-aarch64','-machine','virt','-nodefaults','-cpu','cortex-a57',
         '-icount','shift=0,align=off,sleep=off','-smp','1','-m','128M','-display','none',
         '-serial','stdio','-monitor','none','-kernel',str(image)]
    with sp.Popen(cmd,stdout=sp.PIPE) as proc:
        try:
            signal.alarm(20)
            result=int(proc.stdout.readline())
            ticks=int(proc.stdout.readline())
            if result!=50005000 or ticks<=0:
                raise ValueError((result,ticks))
            return ticks
        finally:
            signal.alarm(0)
            proc.kill()

def timeout(*args):
    raise TimeoutError('guest did not finish')
signal.signal(signal.SIGALRM,timeout)
with tempfile.TemporaryDirectory() as tmp:
    for level in range(4):
        out=Path(tmp)/'kernel'
        cmd=['./virelc','--target','arm64-virt-runtime','tests/fixtures/bench/kernel.vir','-o',str(out),
             '--allow-hardware','counter','--opt-level',str(level),'--mmu','on']
        builds=[]
        samples=[]
        for i in range(4):
            start=time.monotonic()
            sp.run(cmd,stdout=sp.DEVNULL,check=True,timeout=60)
            if i:
                builds.append((time.monotonic()-start)*1000)
                samples.append(run(out))
        print(f'O{level} ELF={out.stat().st_size} bytes, build={median(builds):.1f} ms, ticks={samples}')
