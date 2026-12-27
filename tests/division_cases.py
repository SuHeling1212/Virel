"""Independent seeded arbitrary-integer division/remainder/power oracle."""
import random,sys
from pathlib import Path
rng=random.Random(38692)
lines=['func div(a,b) { io.println(a/b) }','func rem(a,b) { io.println(a%b) }','func power(a,b) { io.println(a**b) }']
out=[]
for i in range(10):
    b=(rng.getrandbits(rng.choice([32,64,96,128])) or 1)*rng.choice([-1,1])
    q=rng.getrandbits(rng.choice([32,64,96]))*rng.choice([-1,1])
    a=b*q
    lines.append(f'div({a},{b})')
    out.append(str(q))
    a=abs(a)+rng.randrange(abs(b))
    lines.append(f'rem({a},{abs(b)})')
    out.append(str(a%abs(b)))
for a,b in [(0,0),(-7,31),(37,17),(2,129),(-1,2**80+1),(-1,2**80),(1,2**100)]:
    lines.append(f'power({a},{b})')
    out.append(str(a**b))
Path(sys.argv[1]).write_text('\n'.join(lines)+'\n')
print(r'\n'.join(out))
