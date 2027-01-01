"""Real AArch64: >128 locals, >4 KiB frames, stack arguments and GC roots."""
import signal
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
# At O0 700 local words already cross 4096 bytes. At O2 each array has
# an additional ownership witness. A live array at the highest offset
# must survive collections in a nested function and remain reachable.
n=700
init='\n'.join(f'v{i}=[{i}]' for i in range(n))
sum_code='\n'.join(f's=s+v{i}[0]' for i in range(n))
source=f"""
func churn() {{
    i=0
    while i<2000 {{ a=array.fill(128,i); i++ }}
    return 7
}}
func large(a,b,c,d,e,f,g,h,k,l) {{
{init}
    r=churn()
    s=0
{sum_code}
    return s+r+a+b+c+d+e+f+g+h+k+l
}}
io.println(large(1,2,3,4,5,6,7,8,9,10))
"""
for level in (0,1,2,3):
    got=guest(source,131072,1,level)
    assert got==[n*(n-1)//2+7+55],(level,got)
    print("large frame O"+str(level),got,flush=True)
# Entry frame as well, independent of function scopes.
entry=init+'\ns=0\n'+sum_code+'\nio.println(s)'
assert guest(entry,131072,1,2)==[n*(n-1)//2]
