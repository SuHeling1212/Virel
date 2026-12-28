"""Length queries must neither publish an alias nor invalidate snapshots."""
import statistics,signal
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
for size in (32,128,512):
    src=f"""clock=hardware.register("CNTVCT_EL0")
b=0
while b<9 {{
    a=array.fill({size},0); old=a; i=0; t=clock.read()
    while i<#a {{ if i%2==0 {{ a[i]=i+1 }}; i++ }}
    elapsed=clock.read()-t
    io.println(a[{size-2}]+old[{size-2}]); io.println(elapsed); b++
}}"""
    for level in (2,3):
        d=guest(src,32768,18,level)
        assert d[::2]==[size-1]*9
        t=d[1::2]
        print(size,level,statistics.median(t),max(t),round(t[-1]/t[0],3))
