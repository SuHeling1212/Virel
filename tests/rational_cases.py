"""Independent exact rational oracle using Python Fraction."""
from fractions import Fraction
import random,sys
from pathlib import Path
rng=random.Random(92127)
cases=[(5,2,2,3),(-1,3,2,7),(0,3,-4,9),(2,-3,9,7),(2**80+1,2**40,2**72+1,2**36),(2**96,2**70,3,2**41)]
for _ in range(8):
    cases.append(tuple(rng.choice([n for n in range(-30,31) if n]) for k in range(4)))
lines=['func test(a,b,c,d) { x=a/b; y=c/d; io.println(x+y); io.println(x-y); io.println(x*y); io.println(x/y); io.println(x==y); io.println(x<y); io.println(-x) }']
out=[]
for a,b,c,d in cases:
    x,y=Fraction(a,b),Fraction(c,d)
    lines.append(f'test({a},{b},{c},{d})')
    out.extend([str(x+y),str(x-y),str(x*y),str(x/y),str(x==y).lower(),str(x<y).lower(),str(-x)])
Path(sys.argv[1]).write_text('\n'.join(lines)+'\n')
print(r'\n'.join(out))
