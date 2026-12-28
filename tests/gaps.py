"""Mix retained traced and pointer-free blocks with dead gaps and tails."""
import random
import signal
from sustained import guest,expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(730)
for heap in (4096,8192,32768):
    code=['class Box { v=0 }','keep=new Box()','keep.v=321']
    expected=321
    terms=['keep.v']
    for i in range(8):
        size=rng.randrange(1,12)*8
        value=rng.randrange(1,999999)
        code.append(f'gap=array.fill({rng.randrange(5,42)},7)')
        if i%2:
            code.append(f'm{i}=Memory.allocate({size}); m{i}.write(0,8,{value})')
            terms.append(f'm{i}.read(0,8)')
        else:
            code.append(f'm{i}=new Box(); m{i}.v={value}')
            terms.append(f'm{i}.v')
        expected+=value
    code.append('b=0; while b<32 { i=0; while i<100 { gap=array.fill(8+i%49,i); i++ }; io.println('+'+'.join(terms)+'); b++ }')
    for level in (0,3):
        assert guest('\n'.join(code),heap,32,level)==[expected]*32
print('retained gaps and tails passed')

# Freed payloads previously containing nonzero data must be cleared even if
# a new region reuses the head directly, before any explicit write.
for heap in (2048,4096,8192):
    for level in (0,3):
        src="""b=0
while b<16 {
    acc=0; i=0
    while i<128 {
        m=Memory.allocate(64)
        acc=acc+m.read(0,8)+m.read(56,8)
        m.write(0,8,12345); m.write(56,8,9876)
        i++
    }
    io.println(acc); b++
}"""
        assert guest(src,heap,16,level)==[0]*16
print('zero on reuse passed')
