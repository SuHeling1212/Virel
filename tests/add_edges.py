"""Exact oracle for compact overflow and mixed representation arithmetic."""
import random
import signal
from sustained import guest,expire

signal.signal(signal.SIGALRM,expire)
rng=random.Random(844)
limit=1<<62
inputs=[edge+delta for edge in (-limit,0,limit) for delta in range(-2,3)]
inputs.extend(rng.randrange(-(1<<bits),1<<bits) for bits in range(12,190,7))
src=[]
expected=[]
for a in inputs:
    b=rng.choice(inputs)
    src.append(f"""x={a}; y={b}
io.println(x+y); io.println(x-y)
io.println(x++); io.println(x); io.println(--x)
io.println(x--); io.println(x); io.println(++x)
x=x/3; io.println((x+y)*3); io.println((x-y)*3)
io.println((x+1)*3); io.println((x-1)*3)""")
    expected.extend((a+b,a-b,a,a+1,a,a,a-1,a,a+3*b,a-3*b,a+3,a-3))
for level in (0,2,3):
    assert guest('\n'.join(src),32768,len(expected),level)==expected
print(len(expected),'exact results per level')
