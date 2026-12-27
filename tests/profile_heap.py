"""Count guest events in a temporary instrumented compiler, never in a release build.
Run from a Virel checkout, or pass a clean older checkout as the first argument.
The guest is single-core, privileged, and uses the first 48 bytes after the
free-list head for counters. x14/x15 are scratch inside saved slow-path state.
"""
import os
import shutil
import signal
import sys
import tempfile
from pathlib import Path
from sustained import guest, expire

events=['find_loop','collect_heap','gc_sweep_loop','gc_first_free','alloc_reuse']
program="""clock=hardware.register("CNTVCT_EL0")
batch=0
while batch<9 {
    m={"a":0,"b":1,"c":2,"d":3}
    old=m
    i=0
    while i<256 { m["d"]=i; i++ }
    batch++
}
"""+"io.println(clock.read())\n"*len(events)

def instrument():
    heap=Path('stdlib/arm64/LibHeap.java')
    devices=Path('stdlib/arm64/LibDevices.java')
    legacy=not heap.exists()
    if legacy:
        heap=devices=Path('src/RuntimeArm64.java')
    code=heap.read_text()
    for i,event in enumerate(events,1):
        marker=f'label("{event}");'
        assert code.count(marker)==1
        probe=f'imm(14,bitmapEnd+{i*8});ld(15,14,0);addi(15,15,1);st(15,14,0);'
        if not legacy:
            probe=''.join('rt.'+s+';' for s in probe.split(';') if s).replace('bitmapEnd','rt.bitmapEnd')
        code=code.replace(marker,marker+probe)
    heap.write_text(code)
    code=devices.read_text()
    counter='emit(0xd53be040);' if legacy else 'rt.readVirtualCounter();'
    assert code.count(counter)==1
    read='imm(1,bitmapEnd+48);ld(2,1,0);addi(2,2,8);st(2,1,0);imm(0,bitmapEnd);add(0,0,2);ld(0,0,0);'
    if not legacy:
        read=''.join('rt.'+s+';' for s in read.split(';') if s).replace('bitmapEnd','rt.bitmapEnd')
    devices.write_text(code.replace(counter,read))

if __name__=='__main__':
    signal.signal(signal.SIGALRM,expire)
    source=Path(sys.argv[1] if len(sys.argv)>1 else '.').resolve()
    with tempfile.TemporaryDirectory() as tmp:
        for part in ('src','tools','stdlib'):
            if (source/part).is_dir():
                shutil.copytree(source/part,Path(tmp)/part)
        shutil.copy2(source/'virelc',tmp)
        os.chdir(tmp)
        instrument()
        for heap in (8192,65536):
            print(heap,dict(zip(events,guest(program,heap,len(events)))))
