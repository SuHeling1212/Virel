import math,random,sys
from fractions import Fraction
r=random.Random(1729)
expected=[]
with open(sys.argv[1],"w") as f:
    for _ in range(12):
        a=r.randint(-10**15,10**15)
        d=r.randint(1,1000)
        b=r.randint(-10**15,10**15)
        q=Fraction(a,d)
        f.write(f'x={a}/{d}; y={b}; io.println(math.floor(x)); io.println(math.ceil(x)); io.println(math.round(x)); io.println(math.gcd({a},y)); io.println(math.lcm({a},y)); io.println(math.sum([x,y,-x])); io.println(math.sqrt((({a})**2)/({d}**2)))\n')
        rounded=math.floor(abs(q)+Fraction(1,2))*(-1 if q<0 else 1)
        expected.extend([math.floor(q),math.ceil(q),rounded,math.gcd(a,b),math.lcm(a,b),b,abs(q)])
print(r"\n".join(map(str,expected)))
