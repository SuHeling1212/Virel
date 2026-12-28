"""Mixed workloads. Run from repo root with VIREL_CLANG=clang-19.
QEMU icount only. Input generation and output checksums included, UART excluded.
"""
import math
import os
from pathlib import Path
import signal
import statistics
import subprocess as sp
import tempfile

V = """
func gcdBatch(n) {
    total=0; i=1
    while i<=n {
        a=i*37+17; b=i*13+51
        while b!=0 { t=a%b; a=b; b=t }
        total=total+a; i++
    }
    return total
}
func primes(n) {
    count=0; i=2
    while i<=n {
        d=2
        while d*d<=i {
            if i%d==0 { break }
            d++
        }
        if d*d>i { count++ }
        i++
    }
    return count
}
func sieve(n) {
    marks=array.fill(n+1,0); count=0; i=2
    while i<=n {
        if marks[i]==0 {
            count++
            j=i*i
            while j<=n { marks[j]=1; j=j+i }
        }
        i++
    }
    return count
}
func fib(n) {
    if n<2 { return n }
    return fib(n-1)+fib(n-2)
}
func sortKeys(n) {
    data=array.fill(96,0); i=0
    while i<n {
        key=(i*73+29)%101; j=i
        while j>0 and data[j-1]>key { data[j]=data[j-1]; j-- }
        data[j]=key; i++
    }
    s=0; i=0
    while i<n { s=s+data[i]*(i+1); i++ }
    return s
}
class Vec { x=1; y=2 }
func objects(n) {
    p=new Vec(); i=0
    while i<n {
        p.x=(p.x+p.y+i)%997
        p.y=(p.x*3+p.y)%991
        i++
    }
    return p.x*1000+p.y
}
func gray(n) {
    i=0; s=0
    while i<n {
        r=(i*37+13)%256; g=(i*53+17)%256; b=(i*7+11)%256
        s=s+((77*r+150*g+29*b)>>8)
        i++
    }
    return s
}
func motion(n) {
    a=array.fill(256,0); b=array.fill(256,0); i=0
    while i<n { a[i]=(i*37+13)%256; b[i]=(i*41+29)%256; i++ }
    s=0; i=0
    while i<n {
        d=a[i]-b[i]
        if d>24 or d< -24 { s++ }
        i++
    }
    return s
}
func blur(n) {
    a=array.fill(256,0); i=0
    while i<n { a[i]=(i*37+13)%256; i++ }
    s=0; i=1
    while i+1<n {
        if i%16!=0 and i%16!=15 { s=s+((a[i-1]+2*a[i]+a[i+1])>>2) }
        i++
    }
    return s
}
clock=hardware.register("CNTVCT_EL0")
"""
C = """
typedef unsigned long long W;
W virel_u64_1_gcdBatch(W n) {
    W total=0;
    for(W i=1;i<=n;i++){
        W a=i*37+17,b=i*13+51;
        while(b){W t=a%b; a=b; b=t;}
        total+=a;
    }
    return total;
}
W virel_u64_1_primes(W n){
    W count=0;
    for(W i=2;i<=n;i++){
        W d=2;
        while(d*d<=i){if(i%d==0)break; d++;}
        if(d*d>i)count++;
    }
    return count;
}
W virel_u64_1_sieve(W n){
    if(n>1000)return 0;
    W marks[1001],count=0;
    for(W i=0;i<=n;i++)marks[i]=0;
    for(W i=2;i<=n;i++)if(!marks[i]){
        count++;
        for(W j=i*i;j<=n;j+=i)marks[j]=1;
    }
    return count;
}
W virel_u64_1_fib(W n){
    if(n<2)return n;
    return virel_u64_1_fib(n-1)+virel_u64_1_fib(n-2);
}
W virel_u64_1_sortKeys(W n){
    W data[96],s=0;
    if(n>96)return 0;
    for(W i=0;i<n;i++){
        W key=(i*73+29)%101,j=i;
        while(j>0 && data[j-1]>key){data[j]=data[j-1];j--;}
        data[j]=key;
    }
    for(W i=0;i<n;i++)s+=data[i]*(i+1);
    return s;
}
W virel_u64_1_objects(W n){
    struct { W x,y; } p={1,2};
    for(W i=0;i<n;i++){p.x=(p.x+p.y+i)%997;p.y=(p.x*3+p.y)%991;}
    return p.x*1000+p.y;
}
W virel_u64_1_gray(W n){
    W s=0;
    for(W i=0;i<n;i++){
        W r=(i*37+13)%256,g=(i*53+17)%256,b=(i*7+11)%256;
        s+=(77*r+150*g+29*b)>>8;
    }
    return s;
}
W virel_u64_1_motion(W n){
    W a[256],b[256],s=0;
    if(n>256)return 0;
    for(W i=0;i<n;i++){a[i]=(i*37+13)%256;b[i]=(i*41+29)%256;}
    for(W i=0;i<n;i++){long long d=(long long)a[i]-(long long)b[i];if(d>24||d< -24)s++;}
    return s;
}
W virel_u64_1_blur(W n){
    W a[256],s=0;
    if(n>256)return 0;
    for(W i=0;i<n;i++)a[i]=(i*37+13)%256;
    for(W i=1;i+1<n;i++)if(i%16!=0&&i%16!=15)s+=(a[i-1]+2*a[i]+a[i+1])>>2;
    return s;
}
"""

def references():
    x,y=1,2
    for i in range(2000):
        x=(x+y+i)%997
        y=(x*3+y)%991
    a=[(i*37+13)%256 for i in range(256)]
    keys=sorted((i*73+29)%101 for i in range(96))
    return {
        'gcdBatch':(1000,sum(math.gcd(i*37+17,i*13+51) for i in range(1,1001))),
        'primes':(1000,168),'sieve':(1000,168),'fib':(16,987),
        'sortKeys':(96,sum(i*k for i,k in enumerate(keys,1))),
        'objects':(2000,x*1000+y),
        'gray':(4096,sum((77*a[i%256]+150*((i*53+17)%256)+29*((i*7+11)%256))>>8 for i in range(4096))),
        'motion':(256,sum(abs(v-(i*41+29)%256)>24 for i,v in enumerate(a))),
        'blur':(256,sum((a[i-1]+2*a[i]+a[i+1])>>2 for i in range(1,255) if i%16 not in (0,15)))
    }

def timeout(*args):
    raise TimeoutError('QEMU stalled')

def measure(image,cases):
    cmd=['qemu-system-aarch64','-machine','virt','-cpu','cortex-a57','-nodefaults',
         '-icount','shift=0,align=off,sleep=off','-smp','1','-m','128M','-display','none',
         '-serial','stdio','-monitor','none','-kernel',image]
    times={}
    with sp.Popen(cmd,stdout=sp.PIPE) as p:
        try:
            signal.alarm(40)
            for name,(_,expected) in cases.items():
                times[name]=[]
                for lang in ('Virel','C'):
                    line=p.stdout.readline().strip()
                    if line!=str(expected).encode():
                        raise ValueError((name,lang,line,expected))
                    times[name].append(int(p.stdout.readline()))
        finally:
            signal.alarm(0)
            p.kill()
    return times

def main():
    signal.signal(signal.SIGALRM,timeout)
    cases=references()
    program=V
    for name,(n,_) in cases.items():
        for prefix in ('','native.'):
            program+=f'''start=clock.read()
result={prefix}{name}({n})
ticks=clock.read()-start
io.println(result)
io.println(ticks)
'''
    with tempfile.TemporaryDirectory() as tmp:
        src,obj,entry,image=[Path(tmp)/n for n in ('mix.c','mix.o','main.vir','main.elf')]
        src.write_text(C)
        entry.write_text(program)
        sp.run([os.environ.get('VIREL_CLANG','clang-19'),'--target=aarch64-none-elf',
                '-O3','-ffreestanding','-mgeneral-regs-only','-c',src,'-o',obj],check=True)
        for level in (0,2,3):
            sp.run(['./virelc','--target','arm64-virt-runtime',entry,'-o',image,
                    '--mmu','on','--neon',os.environ.get('VIREL_NEON','off'),'--allow-hardware','counter','--native-object',obj,
                    '--opt-level',str(level)],check=True)
            runs=[measure(image,cases) for _ in range(3)]
            samples={'C': {}, 'Virel': {}}
            ratios=[]
            for name in cases:
                for run in runs:
                    virel_ticks, c_ticks = run[name]
                    samples['Virel'].setdefault(name, []).append(virel_ticks)
                    samples['C'].setdefault(name, []).append(c_ticks)
                v=statistics.median(samples['Virel'][name])
                c=statistics.median(samples['C'][name])
                if name != 'sieve':  # Keep the historical eight-case mean comparable.
                    ratios.append(v/c)
                print(name,v,c,round(v/c,2))
            if level==3:
                from host_bench import publish
                publish("ARM64 QEMU icount O3", "guest ticks", cases, samples)
            print('geometric mean (original eight)',statistics.geometric_mean(ratios))

    # Diagnostic only. Same access pattern at each capacity. Exclude setup
    # from the timed region and exclude these probes from the geometric mean.
    with tempfile.TemporaryDirectory() as tmp:
        entry,image=[Path(tmp)/n for n in ('probe.vir','probe.elf')]
        text='clock=hardware.register("CNTVCT_EL0")\n'
        probes={}
        for size in (16,64,256,1024):
            probes[size]=(size,2176)
            for write in (False,True):
                body='a[j]=j' if write else ''
                text+=f"""a=array.fill({size},0)
i=0
while i<16 {{ a[i]=i; i++ }}
i=0; s=0
start=clock.read()
while i<256 {{
    j=i%16
    {body}
    s=s+a[j]+1
    i++
}}
ticks=clock.read()-start
io.println(s)
io.println(ticks)
"""
        entry.write_text(text)
        sp.run(['./virelc','--target','arm64-virt-runtime',entry,'-o',image,'--mmu','on','--neon',os.environ.get('VIREL_NEON','off'),
                '--allow-hardware','counter','--opt-level','3'],check=True)
        runs=[measure(image,probes) for _ in range(3)]
        for size in probes:
            print('length/read/write+read',size,*[statistics.median(r[size][i] for r in runs) for i in (0,1)])

if __name__=='__main__':
    main()
