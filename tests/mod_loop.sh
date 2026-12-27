#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
python3 - "$t" <<'PY'
from pathlib import Path
import random,sys
root=Path(sys.argv[1])
rng=random.Random(904)
code=[]
answer=[]
for k,d in enumerate([2,3,8,11,17,255,257,1009,65521,2**30,2**30+1]):
    a,b,c,e,f,g=[rng.randrange(200) for _ in range(6)]
    v='i' if k%2 else 'x'
    code.append(f"""func f{k}(x,i,n) {{
        while i<n {{
            if {v}%2==0 {{ x=({a}*x+i*{b}+{c})%{d} }}
            else {{ x=(x*{e}+{f}*i+{g})%{d} }}
            i++
        }}
        return [x,i]
    }}""")
    for x,i,n in [(0,0,0),(1,3,2),(2**30-1,2**30-3,2**30-1),(2**30,1,8),
                  (2**80,1,5),(rng.randrange(1024),0,81)]:
        code.append(f'io.println(f{k}({x},{i},{n}))')
        while i<n:
            x=((a*x+b*i+c) if (i if k%2 else x)%2==0 else (e*x+f*i+g))%d
            i+=1
        answer.append(str([x,i]))
code.append("""func simple(x,i,n) {
    while i<n { x=(x*3+i+10)%13; i++ }
    return [x,i]
}
io.println(simple(1,0,5/2))
io.println(simple(-1,0,1))
io.println(simple(1,0,3))
func alias(x,i) { while i<x { x=(x+1)%8; i++ }; return [x,i] }
io.println(alias(2,0))
func overflow(x,i) { while i<1 { x=(x*4611686018427387903+1)%17; i++ }; return x }
io.println(overflow(123,0))""")
answer+=['[6, 3]','[7, 1]','[6, 3]','[0, 6]',str((123*(2**62-1)+1)%17)]
(root/'test.vir').write_text('\n'.join(code))
(root/'answer').write_text('\\n'.join(answer))
PY
for lev in 0 2 3; do
    ./virelc --target arm64-virt-runtime "$t/test.vir" -o "$t/test" --opt-level "$lev" --mmu on
    run_image "$t/test" "$(cat "$t/answer")"
done
for x in -1 1/2; do
    echo "func step(x,i) { while i<2 { x=(x+0)%7; i++ }; return x }; io.println(step($x,0))" >"$t/trap.vir"
    for lev in 0 3; do
        ./virelc --target arm64-virt-runtime "$t/trap.vir" -o "$t/trap" --opt-level "$lev"
        run_image "$t/trap" 'Virel trap: integer, division or stack safety violation'
    done
done
