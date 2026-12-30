"""Exercise runtime class dispatch and checked scalar access in ARM64 guests."""
import signal
import subprocess
import tempfile
from pathlib import Path
from sustained import guest, expire

signal.signal(signal.SIGALRM, expire)
base = """
class Record {
    value=1
    private secret=7
    public func show() { return this.value }
    func change(v) { this.value=v }
    private func internal() { return 42 }
}
class Person extends Record {
    name="苏"
    active=false
}
class Box { item=new Person(); items=[new Person()] }
box=new Box().readOnly()
p=new Person()
b=new Record()
b=p
r=b.readOnly()
w=b.writable()
"""
program = base + """
func fields(x) { return x.reflectFields() }
func read(x,key) { return x.reflectGet(key,"missing") }
func write(x,key,v) { return x.reflectSet(key,v) }
assert(fields(r)==["value","name","active"])
assert(r.reflectTypes()==["number","string","boolean"])
assert(r.reflectMethods()==["show/0"])
assert(w.reflectMethods()==["show/0","change/1"])
assert(box.reflectGet("item",new Person()).name=="苏")
assert(box.reflectGet("items",[new Person()])[0].value==1)
key=fields(r)[1]
assert(read(r,key)=="苏")
assert(write(w,key,"鹤凌"))
assert(p.name=="鹤凌")
assert(write(w,"active",true))
assert(r.reflectGet("active",false))
assert(not write(w,"secret",12))
assert(not write(w,"name",123))
assert(r.reflectGet("secret",0)==0)
assert(read(r,"value")=="missing")
for (i=0;i<300;i++) {
    assert(write(w,fields(r)[0],i))
    assert(r.reflectGet("value",0)==i)
}
io.println(p.value)
"""
with tempfile.TemporaryDirectory() as tmp:
    src = Path(tmp)/"check.vir"
    for level in range(4):
        assert guest(program,8192,1,level)==[299]
        for expr, why in [('r.reflectSet("value",2)',"read-only"),
                          ('box.reflectGet("item",new Person()).change(5)',"write access"),
                          ('w.reflectSet("value",p)',"scalar"),
                          ('r.reflectFields(1)',"argument count")]:
            src.write_text(base+expr+"\n")
            res=subprocess.run(["./virelc","--target","arm64-virt-runtime",str(src),
                                "-o",tmp+"/a","--opt-level",str(level)],
                               capture_output=True,text=True,timeout=20)
            assert res.returncode and why in res.stderr, (expr,res.stderr)
    src.write_text(base+"""
func invalidate(x) { x.destroy(); return 12 }
w.reflectSet("value",invalidate(p))
""")
    subprocess.run(["./virelc","--target","arm64-virt-runtime",str(src),"-o",tmp+"/a"],check=True)
    subprocess.run(["python3","tests/check_elf.py",tmp+"/a",
                    "Virel trap: destroyed object reference"],check=True)
print("ARM64 reflection passed")
