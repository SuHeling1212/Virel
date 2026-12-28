import signal,statistics,random
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(992)
for size in (8,128,512):
    xs=[rng.randrange(64) for _ in range(size)]
    src=f"""func sum(a) {{ i=0; s=0; while i<#a {{ s=s+a[i]; i++ }}; return s }}
clock=hardware.register("CNTVCT_EL0")
a={xs}
b=0
while b<9 {{ start=clock.read(); y=sum(a); t=clock.read()-start; io.println(y); io.println(t); b++ }}
io.println(sum([1,2,3/2,4])*2)
io.println(sum([1,2,-3,4]))
io.println(sum([1,2,3,2**100]))
io.println(sum(array.fill(0,0)))
old=a
i=0
while i<#a {{ a[i]=a[i]+1; i++ }}
io.println(sum(a)); io.println(sum(old))
"""
    for level in (0,2,3):
        data=guest(src,131072,24,level)
        assert data[:18:2]==[sum(xs)]*9 and data[18:]==[17,4,(1<<100)+6,0,sum(xs)+size,sum(xs)]
        t=data[1:18:2]
        print(level,size,statistics.median(t),max(t),round(t[-1]/t[0],3))
