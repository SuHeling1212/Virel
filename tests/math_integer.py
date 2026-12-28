"""Differential checks against Python integer arithmetic, including spilled limbs."""
import math
import random
import signal
from sustained import guest, expire

signal.signal(signal.SIGALRM, expire)
rng = random.Random(931)
cases = [(0,0), (0,-1), (-32,0), (-35,-21)]
for bits in (7, 62, 65, 129, 257):
    for _ in range(5):
        cases.append(tuple(rng.randrange(-(1<<bits),1<<bits) for _ in range(2)))
source,expected = [],[]
for a,b in cases:
    source.extend([f'io.println(math.gcd({a},{b}))',
                   f'io.println(math.lcm({a},{b}))',
                   f'io.println(math.sum([{a},{b},1/3,2/3]))'])
    expected.extend((math.gcd(a,b),math.lcm(a,b),a+b+1))
for level in (0,2,3):
    assert guest('\n'.join(source),65536,len(expected),level)==expected
