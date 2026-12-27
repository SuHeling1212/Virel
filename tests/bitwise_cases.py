"""Seeded signed arbitrary-integer bitwise and shift oracle."""
import random,sys
from pathlib import Path
rng=random.Random(87124)
pairs=[(0,-1),(1,-1),(-1,-1),(-2**62,2**62-1),(2**63-1,-2**63),(2**64-1,2**64),(2**128-1,-2**128)]
for _ in range(16):
    a=rng.getrandbits(rng.choice([1,31,32,63,64,128,160]))*rng.choice([-1,1])
    b=rng.getrandbits(rng.choice([1,31,32,63,64,128,160]))*rng.choice([-1,1])
    pairs.append((a,b))
lines=['func bits(a,b) { io.println(a&b); io.println(a|b); io.println(a^b); io.println(~a) }','func shift(a,b) { io.println(a<<b); io.println(a>>b) }']
out=[]
for a,b in pairs:
    lines.append(f'bits({a},{b})')
    out.extend([a&b,a|b,a^b,~a])
for a in [1,-1,2**62-1,-2**62,2**64-1,-(2**96-1),2**128-1,-(2**128+1)]:
    for b in [0,1,31,32,63,64,129]:
        lines.append(f'shift({a},{b})')
        out.extend([a<<b,a>>b])
Path(sys.argv[1]).write_text('\n'.join(lines)+'\n')
print(r'\n'.join(map(str,out)))
