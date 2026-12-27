"""Run with VIREL_LLVM_OPT set to LLVM opt. Reject wrapped polynomial proposals."""
import os
import random
import signal
import statistics
from sustained import differential, expire, guest

signal.signal(signal.SIGALRM,expire)
opt=os.environ.get('VIREL_LLVM_OPT','opt-19')
import shutil
if not shutil.which(opt): raise RuntimeError("install LLVM opt or specify VIREL_LLVM_OPT")
differential(3)
rng=random.Random(928)
program=['func f(x) { return x*3+x*5 }','func h(x) { return f(x) }',
         'func overflow(x) { return x*4294967296*4294967296*4294967296*4294967296 }',
         'io.println(overflow(7))','io.println(h(1/8))']
want=[7<<128,1]
for _ in range(36):
    x=rng.getrandbits(rng.randint(1,220))
    a,b=rng.randrange(1,50),rng.randrange(1,50)
    program.append(f'x={x}; io.println(h(x)); io.println(x*{a}+x*{b})')
    want.extend([8*x,x*(a+b)])
program.append('i=0; y=0; arr=[1,2,3,4]; while i<4 { y=y+arr[i]*arr[i]+i%7; i++ }; io.println(y)')
want.append(36)
for mode in ('off',opt):
    os.environ['VIREL_LLVM_OPT']=mode
    assert guest('\n'.join(program),65536,len(want),3)==want
    for size in (64,512):
        src=f"""func f(x) {{ return x*3+x*5 }}
clock=hardware.register("CNTVCT_EL0")
b=0
while b<9 {{
i=0; sum=0; start=clock.read()
while i<{size} {{ sum=sum+f(i); i++ }}
elapsed=clock.read()-start
io.println(sum); io.println(elapsed); b++
}}"""
        data=guest(src,65536,18,3)
        assert data[::2]==[4*size*(size-1)]*9
        t=data[1::2]
        print(mode,size,statistics.median(t),max(t),t[-1]/t[0])
