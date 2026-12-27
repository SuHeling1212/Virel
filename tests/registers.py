from sustained import guest,expire
import statistics,signal
signal.signal(signal.SIGALRM,expire)
for n in (64,512):
 s=f"""func f(n,x) {{ i=0; while i<n {{ if x>i {{ x=x-1 }} else {{ x=x+1 }}; i++ }}; return x }}
clock=hardware.register("CNTVCT_EL0")
b=0
while b<11 {{ start=clock.read(); y=f({n},1); t=clock.read()-start; io.println(y); io.println(t); b++ }}"""
 d=guest(s,65536,22,2)
 assert d[::2]==[n-1]*11
 print(n,d[::2],statistics.median(d[1::2]),max(d[1::2]))
