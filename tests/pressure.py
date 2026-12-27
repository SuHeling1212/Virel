"""Pressure on retained chains and repeated ranges of digit counts."""
import signal
from sustained import bench, expire
signal.signal(signal.SIGALRM,expire)

for n,heap in [(48,8192),(192,32768)]:
    for kind,work,expect in [
        ('mul','a*b',lambda a,b:a*b),
        ('div','product/b',lambda a,b:a),
        ('rem','a%b',lambda a,b:a%b)]:
        a=(1<<269)+(1<<131)+3548899
        b=(1<<129)+4711
        bench(kind,n,heap,f'a={a}; b={b}; product=a*b; r=0',
              f'r={work}','r',expect(a,b))
    bench('links',n,heap,'head=new Link(); tail=head',
          'node=new Link(); node.value=i; node.next=head; head=node',
          'head.value+head.next.value+tail.value',2*n-3)
