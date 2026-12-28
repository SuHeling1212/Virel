"""Branch polarity, exact comparison and evaluation order across loop guards."""
from fractions import Fraction
from operator import eq,ne,lt,gt,le,ge
import random,signal
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(707)
cases=['i=2; if i++<i { io.println(i) } else { io.println(-1) }',
       'x=3; while x--==x { x=0 }; io.println(x)']
want=[3,2]
for op,cmp in zip(('==','!=','<','>','<=','>='),(eq,ne,lt,gt,le,ge)):
    for _ in range(12):
        a,b=[Fraction(rng.choice([-1,0,1,2**99,-2**104,rng.randrange(-100,100)]),rng.choice([1,3,7])) for _ in range(2)]
        cases.append(f'x={a}; y={b}; if x{op}y {{ io.println(1) }} else {{ io.println(0) }}')
        cases.append(f'if x{op}0 {{ io.println(1) }} else {{ io.println(0) }}')
        want.extend((int(cmp(a,b)),int(cmp(a,0))))
for level in (0,2,3):
    assert guest('\n'.join(cases),65536,len(want),level)==want
print('exact comparison branches passed')
