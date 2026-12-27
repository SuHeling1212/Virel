"""Continuous mixed allocation test, including cyclic garbage and escaped snapshots."""
from sustained import guest, expire
from statistics import median
import signal, os
signal.signal(signal.SIGALRM,expire)
batches=int(os.environ.get("VIREL_BATCHES","128"))
assert batches>=32
source="""
class Link { next=null(Link); payload=[0,0]; key="" }
clock=hardware.register("CNTVCT_EL0")
batch=0
root=new Link()
root.next=root
while batch<BATCHES {
    start=clock.read()
    m={"alpha":batch,"β":0}
    old=m
    s=""
    i=0
    while i<128 {
        a=new Link(); b=new Link()
        a.next=b; b.next=a
        a.payload=[batch,i]
        a.key=s
        m["β"]=i
        s+="猫"
        if i==63 { root=a }
        i++
    }
    elapsed=clock.read()-start
    io.println(number(root.next.next==root)+#root.key+root.payload[0]+root.payload[1]+old["β"]+m["β"]+#s)
    io.println(elapsed)
    batch++
}
"""
for heap in (8192,32768,1048576):
    for level in (0,3):
        data=guest(source.replace("BATCHES",str(batches)),heap,2*batches,level)
        assert data[::2]==[382+i for i in range(batches)]
        t=data[1::2]
        print(heap,level,median(t),sorted(t)[(95*batches-1)//100],max(t),round(median(t[-16:])/median(t[:16]),3),[median(t[i:i+32]) for i in range(0,batches,32)],flush=True)
