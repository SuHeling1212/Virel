"""Independent checks for guarded exit, aliasing, late deoptimization and stride."""
import random
import signal
from sustained import guest, expire

signal.signal(signal.SIGALRM, expire)
source = """
func scan(n,step,alias) {
    data=array.fill(129,0); old=[0]
    if alias { old=data }
    i=0
    while i<n { data[i]=i*3+1; i=i+step }
    io.println(i)
    io.println(old[0])
    j=n; s=0
    while j>0 { j--; s=s+data[j] }
    io.println(s)
}
func divisor(n,d) {
    while d*d<=n { if n%d==0 { break }; d++ }
    return d
}
func shift(a,j) {
    while j>0 and a[j-1]>0 { a[j]=a[j-1]; j-- }
    io.println(j)
    io.println(a[3]*2)
}
shift([0,1/2,7,0],3)
shift([-1,3,8,0],3)
shift([1,2,3,0],3)
shift([0,18446744073709551616,9,0],3)
i=1073741822
while i<1073741823 { i=i+2 }
io.println(i)
"""
expected = [1,14,1,16,0,6,1,18,1073741824]
rng = random.Random(9201)
for j in range(32):
    n, step = rng.randrange(130), rng.randrange(1, 14)
    source += f'scan({n},{step},{str(bool(j%2)).lower()})\n'
    expected.extend([((n+step-1)//step)*step,0,sum(3*i+1 for i in range(0,n,step))])
    x = rng.randrange(2, 20000)
    d = 2
    while d*d <= x and x%d:
        d += 1
    source += f'io.println(divisor({x},2))\n'
    expected.append(d)
for level in (0, 3):
    actual = guest(source, 65536, len(expected), level)
    if actual != expected:
        raise ValueError((level, actual, expected))
    print('Guarded loop results verified', level, len(actual))
