"""Differential tests for real LLVM O3, fallback, and malformed proposals."""
import os
import random
import re
import signal
import subprocess as sp
import tempfile
from pathlib import Path
from sustained import guest, expire

signal.signal(signal.SIGALRM,expire)
opt=os.environ.get('VIREL_LLVM_OPT','opt-19')
rng=random.Random(715)
calls="""func transform(x) { return x*3+x*5 }
func compute(x) { return transform(x+2)+transform(x*2) }
i=0
while i<7 { io.println(compute(i)); i++ }
"""
predicates="""func test(x) { return x*3+x*5==x*8 }
io.println(number(test(1/3)))
io.println(number(test(10000000000000000000000000000000000000000000)))
"""
loops=[]
expected=[]
for j in range(16):
    start=rng.randrange(4)
    limit=rng.randrange(6,300)
    scale=rng.randrange(1,37)
    seed=rng.randrange(2000)
    loops.append(f"""i={start}; s={seed}
while i<{limit} {{ s=s+i*{scale}; i++ }}
io.println(s); io.println(i)""")
    expected.extend([seed+sum(range(start,limit))*scale,limit])
loops.append('i=0; x=2; while i<6 { if i<3 { x=x*2 } else { x=x+3 }; i++ }; io.println(x)')
expected.append(25)
loops.append('i=17; s=0; while i>0 { s=s+i%5; i-- }; io.println(s); io.println(i)')
expected.extend([sum(i%5 for i in range(1,18)),0])
program='\n'.join(loops)
mixed="""func ident(x) { return x }
func effect(x) { io.println(x); return x*2 }
func same(x) { return ident(x)+ident(x) }
io.println(#same("🐦猫"))
io.println(same(7))
io.println(effect(4)*0)
a=0; b=1; while a<140 { b=b*2; a++ }; io.println(b)
i=0; while i<3 { io.println(i); i++ }
i=4; s=2; while i<2 { s=s*3; i++ }; io.println(s)
class P { x=0; public func inc(){ this.x++; return this.x } }
p=new P(); v=p.readOnly(); io.println(v.inc()*0); io.println(p.x)
"""
with tempfile.TemporaryDirectory() as d:
    root=Path(d)
    def compile(src,mode,budget=100000):
        source=root/'a.vir'
        out=root/'a.elf'
        source.write_text(src)
        log=sp.check_output(['./virelc','--target','arm64-virt-runtime',str(source),'-o',str(out),
            '--opt-level','3','--opt-budget',str(budget)],env=dict(os.environ,VIREL_LLVM_OPT=mode),
            text=True,timeout=20)
        return out.read_bytes(),log
    for src,pattern in [(predicates,r'predicates=[1-9]'),(calls,r'cross-function=[1-9]'),(program,r'closed regions=[1-9]')]:
        baseline,_=compile(src,'off')
        candidate,log=compile(src,opt)
        assert re.search(pattern,log) and len(candidate)<len(baseline),(pattern,log)
        assert compile(src,opt)[0]==candidate
        assert compile(src,str(root/'missing'))[0]==baseline
        assert compile(src,opt,0)==compile(src,'off',0)
        print(pattern,len(baseline),len(candidate))
    fake=root/'fake'
    fake.write_text("""#!/bin/sh
while [ "$1" != "-o" ]; do shift; done
echo 'define i128 @p0(i128 %x0) {
ret i128 42
}' > "$2"
""")
    fake.chmod(0o700)
    assert compile(calls,str(fake))[0]==compile(calls,'off')[0]
for mode in ['off',opt]:
    os.environ['VIREL_LLVM_OPT']=mode
    assert guest(predicates,8192,2,3)==[1,1]
    assert guest(program,8192,len(expected),3)==expected
    assert guest(calls,8192,7,3)==[24*i+16 for i in range(7)]
    want=[4,14,4,0,2**140,0,1,2,2,0,1]
    assert guest(mixed,8192,len(want),3)==want
print('LLVM region tests passed')
