"""Neighbor reads and inclusive loops with exact scalar fallbacks."""
import random, signal, statistics
from sustained import guest, expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(811)
func="""func window(a,n) {
    i=1; s=0
    while i<=n { s=s+a[i-1]+a[i]+a[i+1]; i++ }
    return s
}
"""
for size in (16,128,512):
    arr=[rng.randrange(100) for i in range(size)]
    want=sum(sum(arr[i-1:i+2]) for i in range(1,size-1))
    src=func+f"""a={arr}
clock=hardware.register("CNTVCT_EL0")
b=0
while b<11 {{
    start=clock.read(); v=window(a,{size-2}); t=clock.read()-start
    io.println(v); io.println(t); b++
}}
io.println(window([1,2,3],0))
io.println(window([1,2,3,4,5],5/2))
io.println(window([1,2,3,4,5],-3))
io.println(window([1,2,3,4,1/2],3)*2)
io.println(window([1,2,3,4,2**80],3))
io.println(window([1,2,-3,4,5],3))
"""
    for level in (0,2,3):
        data=guest(src,131072,28,level)
        assert data[:22:2]==[want]*11
        assert data[22:]==[0,15,0,45,22+(1<<80),9],data[22:]
        t=data[1:22:2]
        print(level,size,statistics.median(t),max(t),round(t[-1]/t[0],3))

program=[]
expected=[]
for _ in range(24):
    length=rng.randint(8,34)
    xs=[rng.randint(1,20) for _ in range(length)]
    low=rng.randint(1,3)
    high=rng.randint(1,3)
    last=length-high-1
    inclusive=rng.choice([True,False])
    op='<=' if inclusive else '<'
    bound=last if inclusive else last+1
    program.append(f"""a={xs}; old=a; i={low}; n={bound}; total=0
while i{op}n {{
    total=total+a[i-{low}]+a[i+{high}]
    a[i]=a[i-{low}]+a[i+{high}]
    i++
}}
io.println(total); io.println(i); io.println(a[{last}]); io.println(old[{last}])""")
    original=xs[last]
    total=0
    for i in range(low,last+1):
        xs[i]=xs[i-low]+xs[i+high]
        total+=xs[i]
    expected.extend([total,last+1,xs[last],original])
for level in (0,2,3):
    assert guest('\n'.join(program),65536,len(expected),level)==expected
