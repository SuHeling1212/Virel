"""Single boot per configuration. Report guest virtual ticks, never host timings."""
import random
import signal
import statistics
import subprocess as sp
import tempfile
from pathlib import Path

def expire(*_):
    raise TimeoutError("guest UART timeout")

def guest(source, heap, lines, level=2):
    with tempfile.TemporaryDirectory() as d:
        src, elf = Path(d)/'test.vir', Path(d)/'test.elf'
        src.write_text(source, encoding='utf8')
        sp.run(['./virelc','--target','arm64-virt-runtime',str(src),'-o',str(elf),
                '--opt-level',str(level),'--heap-bytes',str(heap),'--allow-hardware','counter'],check=True,stdout=sp.DEVNULL)
        with sp.Popen(['qemu-system-aarch64','-machine','virt','-nodefaults','-cpu','cortex-a57',
                '-icount','shift=0,align=off,sleep=off','-display','none','-serial','stdio',
                '-monitor','none','-kernel',str(elf)], stdout=sp.PIPE) as p:
            try:
                signal.alarm(40)
                return [int(p.stdout.readline()) for _ in range(lines)]
            finally:
                signal.alarm(0)
                p.kill()

def differential(level=2):
    rng=random.Random(714)
    program=[]
    expected=[]
    for _ in range(24):
        a=rng.getrandbits(rng.randrange(64,380))
        b=rng.getrandbits(rng.choice([16,32,64,128])) or 1
        i=rng.randrange(3)
        program.append(f"""a={a}; b={b}; io.println(a%b); io.println(a*b); io.println((a*b)/b)
x=[1,2,3]; y=x; x[{i}]={i+8}; io.println(y[{i}]); io.println(x[{i}])
m={{"猫":1,"ab":2}}; n=m; m["猫"]={i}; io.println(n["猫"]); io.println(m["猫"])""")
        expected.extend([a%b,a*b,a,i+1,i+8,1,i])
    for a in [0,1,2**32-1,2**64,2**128+1,2**239-1]:
        for b in [1,2**32-1,2**32,2**64+1]:
            program.append(f"a={a}; b={b}; io.println(a%b); io.println((a*b)/b); io.println((a*b)/(-b))")
            expected.extend([a%b,a,-a])
    assert guest('\n'.join(program),32768,len(expected),level)==expected

def bench(name,n,heap,init,work,result,expected):
    source=f"""class Link {{ next=null(Link); value=0 }}
clock=hardware.register("CNTVCT_EL0")
batch=0
while batch<9 {{
{init}
i=0
start=clock.read()
while i<{n} {{ {work}; i++ }}
ticks=clock.read()-start
io.println({result})
io.println(ticks)
batch++
}}"""
    data=guest(source,heap,18)
    assert data[::2]==[expected]*9,(name,data)
    t=data[1::2]
    print(name,n,heap,'median',statistics.median(t),'max',max(t),'last/first',round(t[-1]/t[0],3),t,flush=True)

if __name__=='__main__':
    signal.signal(signal.SIGALRM,expire)
    differential()
    for n,heap in [(64,8192),(256,65536),(256,8192)]:
        bench('map',n,heap,'m={"a":0,"b":1,"c":2,"d":3}; old=m','m["d"]=i','m["d"]+old["d"]',n+2)
        bench('text',n,heap,'s=""','s=s+"猫"','#s',n)
        bench('array',n,heap,'x=[1,2,3,4]; y=x','x[2]=i','x[2]+y[2]',n+2)
        a=2**137+789
        bench('mod',n,heap,f'a={a}; r=0','r=(a+i)%1000003','r',(a+n-1)%1000003)
