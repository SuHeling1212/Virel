"""Compare Virel logic optimization levels on identical checked QEMU workloads.

Run without arguments for O0..O3 with LLVM disabled; pass the path to opt-19
to measure O3 with LLVM. Virtual counter ticks, not physical CPU wall time.
"""
import os,sys,json,statistics,signal,subprocess as sp,tempfile
from pathlib import Path
root=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(root/'tests'))
from workloads import V, references, timeout
os.chdir(root)
signal.signal(signal.SIGALRM,timeout)
cases=references()
cases['repeatedExpr']=(512,4*512*511)
program=V+'''
func logicExpr(x) { return x*3+x*5 }
func repeatedExpr(n) {
    i=0; total=0
    while i<n { total=total+logicExpr(i); i++ }
    return total
}
'''
for name,(n,_) in cases.items():
    program+=f'''start=clock.read()
result={name}({n})
ticks=clock.read()-start
io.println(result)
io.println(ticks)
'''
modes=[(0,'off'),(1,'off'),(2,'off'),(3,'off')]
if len(sys.argv)>1:
    modes=[(3,sys.argv[1])]
with tempfile.TemporaryDirectory() as tmp:
    src=Path(tmp)/'logic.vir'; image=Path(tmp)/'logic.elf'
    src.write_text(program)
    for level,mode in modes:
        env=dict(os.environ,VIREL_LLVM_OPT=mode)
        sp.run(['./virelc','--target','arm64-virt-runtime',src,'-o',image,'--mmu','on','--allow-hardware','counter','--opt-level',str(level)],check=True,env=env)
        samples={name:[] for name in cases}
        for run in range(3):
            cmd=['qemu-system-aarch64','-machine','virt','-cpu','cortex-a57','-nodefaults','-icount','shift=0,align=off,sleep=off','-smp','1','-m','128M','-display','none','-serial','stdio','-monitor','none','-kernel',image]
            with sp.Popen(cmd,stdout=sp.PIPE) as p:
                try:
                    signal.alarm(60)
                    for name,(_,expected) in cases.items():
                        line=p.stdout.readline().strip()
                        assert line==str(expected).encode(),(name,line,expected)
                        ticks=int(p.stdout.readline())
                        assert ticks>0
                        samples[name].append(ticks)
                finally:
                    signal.alarm(0);p.kill()
        print(json.dumps(dict(level=level,llvm=mode,medians={n:statistics.median(v) for n,v in samples.items()},samples=samples)),flush=True)
