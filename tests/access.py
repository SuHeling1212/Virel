"""Static access checks must survive specialization, dispatch and aliases."""
import signal, tempfile, subprocess
from pathlib import Path
from sustained import guest, expire
signal.signal(signal.SIGALRM,expire)
base="""
class Cell {
    value=1
    func set(x) { this.value=x }
    private func bump() { this.value++ }
    public func tick() { this.bump(); return this.value }
    public func self() { return this }
    func other(x) { x.bump() }
}
class Child extends Cell { public func tick() { return super.tick()+1 } }
class Pair {
    cell=new Cell(); items=[1,2]
    public func nested() { return [{"k":this.cell}] }
    public func region() { return Memory.allocate(16) }
}
func modify(x) { x.set(8) }
a=new Cell()
r=a.readOnly()
w=a.writable()
p=new Pair()
q=p.readOnly()
"""
bad={
'q.nested()[0]["k"].set(2)':'write access',
'q.nested()[0]["k"].destroy()':'owner required',
'q.region()':'unrestricted capability',
'p.writable().cell.destroy()':'owner required',
'q.cell.writable()':'upgrade',
'v=new Child(); v=r':'inconsistent type',

'r.set(2)':'write access','r.value=2':'read-only','r.value++':'read-only',
'r.writable()':'upgrade','w.destroy()':'owner required','r.destroy()':'owner required',
'a.bump()':'private method','a.other(a)':'private method','modify(r)':'write access',
'r.self().set(1)':'write access','q.cell.set(3)':'write access','q.items[0]=1':'read-only',
'xs=[r]; xs[0].set(3)':'write access','m={"a":r}; m["a"].set(3)':'write access',
'class Weak extends Cell { func tick() { return 1 } }':'reduce visibility',
}
good=base+"""
w.set(8)
io.println(r.tick())
io.println(a.value)
io.println(number(a==r))
c=new Child()
v=c.readOnly()
io.println(v.tick())
io.println(q.cell.tick())
io.println(p.cell.value)
parent=new Cell()
parent=c
view=parent.readOnly()
io.println(number(c==view))
io.println(number(view==c))
io.println(number(c!=view))
io.println(number(q.nested()[0]["k"]==p.cell))
c.destroy()
io.println(number(view.exists()))
"""
with tempfile.TemporaryDirectory() as tmp:
    src=Path(tmp)/'a.vir'
    for level in (0,2,3):
        assert guest(good,8192,11,level)==[9,9,1,3,2,2,1,1,0,1,0]
        for stmt,reason in bad.items():
            src.write_text(base+stmt+'\n')
            p=subprocess.run(['./virelc','--target','arm64-virt-runtime',str(src),'-o',tmp+'/a','--opt-level',str(level)],capture_output=True,text=True,timeout=20)
            assert p.returncode and reason in p.stderr,(stmt,p.stderr)
print('access checks passed')
