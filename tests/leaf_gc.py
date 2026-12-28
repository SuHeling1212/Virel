"""A numeric limb matching a discarded region must not keep it alive."""
import signal
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
for level in (0,2,3):
    for size in (512,768,800):
        # First allocation payload on the virt runtime, after its two-word header.
        address=0x42000010
        src=f"""junk=Memory.allocate({size})
junk=Memory.allocate(8)
x=18446744073709551616
x=x+{address}
i=0
while i<64 {{ t=Memory.allocate({size}); i++ }}
io.println(x)"""
        assert guest(src,2048,1,level)==[(1<<64)+address]
    # Rational objects still contain two managed number references.
    src="""func ratio(x,y) { return x/y }
r=ratio(18446744073709551617,36893488147419103235)
i=0
while i<512 { scratch=Memory.allocate(128); i++ }
io.println(r*36893488147419103235)"""
    assert guest(src,4096,1,level)==[(1<<64)+1]
print('numeric limbs and rational roots passed')

# Slicing and concatenation share a copy loop with strings. The retained
# object must stay reachable solely through the resulting array.
src="""class Cell { n=0 }
func make() {
    c=new Cell(); c.n=72
    a=array.concat([new Cell()],[c])
    return array.slice(a,1,2)
}
keep=make()
s="猫"+"🐦"
i=0
while i<300 { junk=Memory.allocate(256); i++ }
io.println(keep[0].n)
io.println(number(s[1]=="🐦"))
"""
for level in (0,2,3):
    assert guest(src,4096,2,level)==[72,1]
print('array roots and Unicode passed')

# Keep the first field, first array slot, map and captured function alive
# while unrelated regions churn through the free list.
src="""class Cell { v=0 }
class Holder { cell=new Cell() }
func read(h,x) { return h.cell.v+x }
func make() { h=new Holder(); h.cell.v=37; return bind(read,h) }
items=[{"k":make()}]
i=0
while i<500 { scratch=Memory.allocate(128); i++ }
f=items[0]["k"]
io.println(f(5))"""
for level in (0,2,3):
    assert guest(src,4096,1,level)==[42]

# Both inherited and derived fields must be traced, even when bools
# precede, separate and follow the reference-bearing fields.
src="""class Box { n=0 }
class Parent { first=true; left=new Box(); mid=false }
class Pair extends Parent { right=new Box(); last=true }
func makePair() {
    p=new Pair()
    p.left.n=123456789012345678901234567890
    p.right.n=7/11
    return p
}
p=makePair()
i=0
while i<600 { junk=Memory.allocate(192); i++ }
io.println(number(p.left.n==123456789012345678901234567890))
io.println(number(p.right.n==7/11))
"""
for level in (0,2,3):
    assert guest(src,4096,2,level)==[1,1]

# Earlier frames each own a different object. Churn the heap in the
# deepest frame, then read every saved field while unwinding.
src="""class Box { value=0 }
func nested(n) {
    box=new Box()
    box.value=n*n+1
    if n==0 {
        i=0
        while i<400 { garbage=Memory.allocate(192); i++ }
        return box.value
    }
    subtotal=nested(n-1)
    return subtotal+box.value
}
io.println(nested(23))
"""
for level in (0,2,3):
    assert guest(src,4096,1,level)==[sum(n*n+1 for n in range(24))]
