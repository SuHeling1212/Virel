import signal,statistics
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
for size in (64,512,2048):
    src=f"""func step(x) {{ if x<0 {{ return -x }}; return x+1 }}
func calc(n,x) {{ i=0; while i<n {{ x=step(x); i++ }}; return x }}
clock=hardware.register("CNTVCT_EL0")
b=0
while b<9 {{ start=clock.read(); y=calc({size},1); t=clock.read()-start; io.println(y); io.println(t); b++ }}
io.println(calc(13/2,18446744073709551616))
"""
    for level in (2,3):
        data=guest(src,8192,19,level)
        assert data[:-1:2]==[size+1]*9 and data[-1]==(1<<64)+7
        t=data[1::2]
        print(size,level,statistics.median(t),max(t),t[-1]/t[0])

# Recursive callees use the same register cache. The caller must recover
# the bound and the post-incremented index after each return.
src="""func tree(n) {
    if n<2 { return 1 }
    i=0; s=0
    while i<n { s=s+tree(i++); i=i+0 }
    return s
}
"""
for level in (0,2,3):
    assert guest(src+'io.println(tree(9))',8192,1,level)==[256]
