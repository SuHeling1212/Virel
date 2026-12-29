"""Independent application oracles. Run from the repository root."""
import json, os, random, re, signal
from pathlib import Path
from sustained import guest, expire
signal.signal(signal.SIGALRM,expire)
rng=random.Random(20261228)
src=Path('tests/fixtures/acceptance/workloads.vir').read_text()
checks=[]
def check(expr,value):
    checks.append((expr,int(value)))
def quote(x):
    return json.dumps(x,ensure_ascii=False)
for bad in ('[1,]','[1','01','[,,]','[1]2','-'):
    check(f'parse({quote(bad)})',-9999)
for _ in range(12):
    a,b,c,d=[rng.randint(1,99) for i in range(4)]
    tree=[a,[-b,[],[c,d]],10**35]
    check(f'parse({quote(quote(tree))})',a-b+c+d+10**35)
    check(f'calculate("({a}+{b}*{c})/{d}")*{d}',a+b*c)
    s=''.join(rng.choices('猫ab',k=rng.randrange(9)))
    pat=''.join(rng.choice('猫ab.')+rng.choice(['','*']) for i in range(5))
    check(f'number(match("{s}","{pat}",0,0))',re.fullmatch(pat,s)!=None)
    arr=[rng.randrange(-50,51) for i in range(16)]
    h=0
    for x in sorted(arr):h=h*101+x+50
    check(f'sortedHash({arr})',h)
    n=7
    edges=[(rng.randrange(n),rng.randrange(n),rng.randrange(30)) for i in range(24)]
    dist=[0]+[1000000]*(n-1)
    seen=set()
    while len(seen)<n:
        u=min(set(range(n))-seen,key=dist.__getitem__)
        seen.add(u)
        for f,t,w in edges:
            if f==u:dist[t]=min(dist[t],dist[f]+w)
    check(f'distance({n},{[x for edge in edges for x in edge]})',dist[-1])
    ops=rng.choices(range(10),k=48)
    db=[0,0]; saved=db.copy()
    for op in ops:
        if op==0:saved=db.copy()
        elif op==1:db=saved.copy()
        else:db[op%2]+=op
    check(f'ledger({ops})',100000*db[0]+db[1])
    x,y=rng.randrange(8),rng.randrange(8)
    blocked=rng.choices([0,1],k=64)
    moves=[(x+i,y+j) for i in (-2,-1,1,2) for j in (-2,-1,1,2) if abs(i)!=abs(j)]
    check(f'knight({x},{y},{blocked})',sum(not blocked[j*8+i] for i,j in moves if 0<=i<8 and 0<=j<8))
    check(f'interpret([{a},{b},-1,{c},{d},-1,-2])',(a+b)*(c+d))
body='\n'.join('io.println('+e+')' for e,_ in checks)
source=src+'\n'+body
for level,llvm in [(0,'off'),(1,'off'),(2,'off'),(3,'off'),(3,'opt-19')]:
    os.environ['VIREL_LLVM_OPT']=llvm
    for heap in (16384,1048576):
        got=guest(source,heap,len(checks),level)
        for value,(expr,want) in zip(got,checks):
            assert value==want,(level,heap,expr,value,want)
        print(level,llvm,heap,len(got),'passed',flush=True)
