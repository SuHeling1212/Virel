"""Verify dynamic LLVM loop proposals against exact counts and fallback."""
import os, random, signal, statistics
from sustained import guest, expire
signal.signal(signal.SIGALRM,expire)
opt=os.getenv('VIREL_LLVM_OPT','opt-19')
rng=random.Random(732)
for mode in ('off',opt):
    os.environ['VIREL_LLVM_OPT']=mode
    rng.seed(732)
    for k in (1,8,17,1073741823):
        src=[f'func f(n,i,s) {{ while i<n {{ s=s+{k}; i++ }}; return s+i }}']
        want=[]
        for _ in range(18):
            n=rng.randint(-3,40)
            i,s=rng.choice([0,0,2]),rng.choice([0,0,-8,1<<80])
            src.append(f'io.println(f({n}/2,{i},{s}))')
            count=max(0,(n+1)//2-i)
            want.append(s+i+(k+1)*count)
        for start,end,seed in [(0,2048,0),(-17,13,-4),(7,2,3),(-9,-1,2**62-2),
                               (2**62-6,2**62-1,-2**62),(-2**62,-2**62+3,5)]:
            src.append(f'io.println(f({end},{start},{seed}))')
            want.append(seed+start+max(0,end-start)*(k+1))
        src.append('clock=hardware.register("CNTVCT_EL0")')
        for size in (32,2048):
            src.append(f'b=0; while b<9 {{ start=clock.read(); v=f({size}+3,3,-7); t=clock.read()-start; io.println(v); io.println(t); b++ }}')
        out=guest('\n'.join(src),65536,len(want)+36,3)
        assert out[:len(want)]==want
        for size,offset in ((32,len(want)),(2048,len(want)+18)):
            data=out[offset:offset+18]
            assert data[::2]==[size*(k+1)-4]*9
            t=data[1::2]
            print(mode,k,size,statistics.median(t),max(t),t[-1]/t[0])
