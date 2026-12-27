"""Differential stress for string snapshots, scalar lengths and object identity."""
import random
import signal
from sustained import guest, expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(290)
lines=['class Cell { value=0 }','s=""; saved=s','cell=new Cell(); m={"a":cell}; old=m']
want=[]
s=saved=''
for i in range(76):
    if rng.randrange(5)==0:
        lines.append("saved=s")
        saved=s
    t=rng.choice(['猫','🐦','é','','a','é','🪐鱼'])
    lines.append(('s=s+' if i%2 else 's+=')+'"'+t+'"')
    s+=t
    lines.append(f'io.println(#saved); io.println(#s); io.println(number(s=="{s}")); io.println(number(saved=="{saved}"))')
    want.extend([len(saved),len(s),1,1])
lines.extend(['m["a"]=new Cell(); cell.value=7; m["a"].value=9',
              'io.println(old["a"].value); io.println(m["a"].value)'])
want.extend([7,9])
for level in (0,2,3):
    assert guest('\n'.join(lines),16384,len(want),level)==want
print("snapshot and Unicode checks passed")
