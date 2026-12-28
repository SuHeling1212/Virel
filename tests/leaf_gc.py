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
