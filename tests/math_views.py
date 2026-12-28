"""Independent exact arithmetic oracle for source-level math helpers."""
from fractions import Fraction
from pathlib import Path
from random import Random
from subprocess import run
from tempfile import TemporaryDirectory

rng=Random(828)
with TemporaryDirectory() as tmp:
    src=Path(tmp)/'math.vir'
    elf=Path(tmp)/'math.elf'
    calls=[]
    expected=[]
    for bits in (5,62,128,256):
        for _ in range(4):
            x,y=[Fraction(rng.randrange(-(1<<bits),1<<bits),rng.randrange(1,10)) for _ in range(2)]
            calls.append(f'x={x}; y={y}; io.println(math.abs(x)); io.println(math.min(x,y)); io.println(math.max(x,y))')
            expected.extend(map(str,(abs(x),min(x,y),max(x,y))))
    for base in (Fraction(-2,3),Fraction(1,7),Fraction(2**65+1)):
        for exponent in (-3,-1,0,1,2,5):
            calls.append(f"io.println(math.pow({base},{exponent}))")
            expected.append(str(base**exponent))
    src.write_text('\n'.join(calls))
    for level in ('0','3'):
        run(['./virelc','--target','arm64-virt-runtime',src,'-o',elf,'--opt-level',level],check=True)
        run(['python3','tests/check_elf.py',elf,r'\n'.join(expected)],check=True)
