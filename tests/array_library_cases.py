from fractions import Fraction
import random,sys
rng=random.Random(20261227)
def fmt(values):
    return '['+', '.join(map(str,values))+']'
expected=[]
with open(sys.argv[1],'w') as f:
    for n in (0,1,2,3,7,8,9,17,30,33):
        vals=[Fraction(rng.randint(-1000,1000),rng.randint(1,13)) for _ in range(n)]
        f.write(f'a={fmt(vals)}; b=array.sort(a); io.println(b); io.println(a)\n')
        expected.extend([fmt(sorted(vals)),fmt(vals)])
print(r'\n'.join(expected))
