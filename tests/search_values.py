"""Source-level array search must preserve value equality and object identity."""
import random
import signal
from sustained import guest,expire

signal.signal(signal.SIGALRM,expire)
rng=random.Random(74291)
source=['''class Cell { value=7 }
a=new Cell()
b=new Cell()
io.println(array.indexOf([a,b,a],b))
io.println(number(array.contains([a],new Cell())))
io.println(array.indexOf([[1,2],[2,1]],[2,1]))
io.println(array.indexOf(["猫🐦","猫","🐦"],"🐦"))
io.println(array.indexOf([2/3,1/2,3/6],0.5))
io.println(array.indexOf([],7))''']
expected=[1,0,1,2,1,-1]
for size in (1,8,32,70):
    values=[rng.randrange(-12,12) for _ in range(size)]
    source.append(f'xs={values}')
    for value in (values[0],values[-1],0,17):
        source.append(f'io.println(array.indexOf(xs,{value}))')
        source.append(f'io.println(number(array.contains(xs,{value})))')
        expected.extend([values.index(value) if value in values else -1,int(value in values)])
for level in (0,1,2,3):
    assert guest('\n'.join(source),8192,len(expected),level)==expected
