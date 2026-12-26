"""Generate reproducible cross-checks using independent Python integer arithmetic."""
import random,sys
from pathlib import Path
rng=random.Random(185357)
pairs=[(2**128-1,1),(2**128,1),(-2**128,2**128-1),(2**62-1,1),(-2**62,-1),(2**62-1,2**62-1),(-2**63,-2**63),(2**96,0),(0,-2**95),(2**128,-2**128),(2**32-1,2**32-1)]
for _ in range(12):
    a=rng.getrandbits(rng.choice([31,63,64,96,128,160]))
    b=rng.getrandbits(rng.choice([31,63,64,96,128,160]))
    pairs.append((a*rng.choice([-1,1]),b*rng.choice([-1,1])))
lines=['func test(a,b) { io.println(a+b); io.println(a-b); io.println(a*b); io.println(a<b); io.println(a==b); io.println(-a) }']
out=[]
for a,b in pairs:
    lines.append(f'test({a},{b})')
    out.extend([str(a+b),str(a-b),str(a*b),str(a<b).lower(),str(a==b).lower(),str(-a)])
Path(sys.argv[1]).write_text('\n'.join(lines)+'\n')
print(r'\n'.join(out))
