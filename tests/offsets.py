"""Differential checks for checked array offsets and tagged comparisons."""
import random
import signal
from sustained import guest, expire
signal.signal(signal.SIGALRM, expire)
rng=random.Random(117)
arr=[rng.randrange(-999,1000) for _ in range(48)]
src=[f'a={arr}', 'snap=a', 'a[1]=9876']
want=[]
for _ in range(48):
    j=rng.randrange(len(arr))
    delta=rng.choice([-4095,-4096,-1,0,1,4095,4096])
    src.append(f'i={j-delta}; io.println(snap[i{delta:+}])')
    want.append(arr[j])
    x=rng.randrange(-(1<<64),1<<64)
    src.append(f'x={x}; io.println(number(x<i)); io.println(number(i>=x))')
    want.extend([int(x<j-delta),int(j-delta>=x)])
src.append('x=1/3; io.println(number(x>0)); io.println(number(x<=1))')
want.extend([1,1])
for level in (0,2,3):
    assert guest('\n'.join(src),65536,len(want),level)==want
print('checked offsets and comparisons passed')
