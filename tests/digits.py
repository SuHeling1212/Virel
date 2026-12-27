"""QEMU differential checks with normalized and unnormalized leading digits."""
from sustained import guest, expire
import random
import signal
signal.signal(signal.SIGALRM,expire)
rng=random.Random(433)
B=2**32
for batch in range(16):
    lines=[]
    expected=[]
    for i in range(64):
        words=rng.randrange(1,10)
        top=rng.choice([1,2,B//2-1,B//2,B-1,rng.randrange(1,B)])
        d=top*B**words+rng.getrandbits(32*words)
        q=rng.choice([0,1,B-1,B+1,rng.getrandbits(320)])
        r=rng.choice([0,1,d-1,rng.randrange(d)])
        a=q*d+r
        lines.append(f'a={a}; d={d}; r=a%d; io.println(r); io.println((a-r)/d)')
        expected.extend([r,q])
    assert guest('\n'.join(lines),32768,len(expected),batch%4)==expected,batch
print("1024 quotient/remainder pairs passed")
