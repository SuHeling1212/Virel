"""Loop backedges, disjoint ranges, spills, recursion and short circuit."""
import random,signal
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(4021)
for count in (3,8,12):
    args=[f'n{i}' for i in range(count)]
    body=['s=0']
    for i,n in enumerate(args):
        body.append(f'i{i}=0; while i{i}<{n} {{ if i{i}>2 and step(i{i})>4 {{ s=s+i{i} }}; i{i}++ }}')
    body.append('return s')
    source=['func step(x) { return x+1 }',
            'func work('+','.join(args)+') { '+'; '.join(body)+' }']
    source.append('func local(n) { s=0; '+'; '.join(
        f'i{i}=0; while i{i}<n {{ s=s+i{i}; i{i}++ }}' for i in range(count))+'; return s }')
    want=[]
    for _ in range(12):
        values=[rng.randrange(2,24) for _ in args]
        source.append('io.println(work('+','.join(map(str,values))+'))')
        want.append(sum(sum(range(4,n)) for n in values))
        source.append(f'io.println(local({values[0]}))')
        want.append(count*sum(range(values[0])))
    for level in (0,2,3):
        assert guest('\n'.join(source),16384,len(want),level)==want

# Twelve overlapping loop-bound parameters, plus a shared induction register
# live across a call with stack arguments. The callee has its own register loop.
params=','.join(f'n{i}' for i in range(12))
body='; '.join(f'i{i}=0; while i{i}<n{i} {{ s=s+callee(1,2,3,4,5,6,7,8,i{i}); i{i}++ }}' for i in range(12))
source=['func callee(a,b,c,d,e,f,g,h,x) { j=0; while j<x { j++ }; return j+h }',
        f'func pressure({params}) {{ s=0; {body}; return s }}']
want=[]
for _ in range(16):
    values=[rng.randrange(1,15) for _ in range(12)]
    source.append('io.println(pressure('+','.join(map(str,values))+'))')
    want.append(sum(n*(n-1)//2+8*n for n in values))
for level in (0,2,3):
    assert guest('\n'.join(source),16384,len(want),level)==want
