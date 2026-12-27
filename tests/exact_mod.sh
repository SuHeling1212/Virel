#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$tmp" <<'PY'
from pathlib import Path
import random,sys
p=Path(sys.argv[1])
rng=random.Random(17)
limit=2**62-1
code=[]
answers=[]
for k,d in enumerate([1,2,3,7,16,65521,2**31-1,2**32+1,2**61,limit-1,limit]):
    code.append(f'func rem{k}(x) {{ return x%{d} }}')
    for x in [0,1,d-1,d,d+1,limit//d*d,limit-1,limit,limit+1,2**100+3]+[rng.randrange(limit) for _ in range(12)]:
        code.append(f'io.println(rem{k}({x}))')
        answers.append(str(x%d))
code.append('x=7; y=x++; io.println(y); x--; io.println(x)')
answers+=['7','7']
(p/'test.vir').write_text('\n'.join(code))
(p/'answer').write_text('\\n'.join(answers))
PY
for lev in 0 2 3; do
    ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/rem" --opt-level "$lev"
    run_image "$tmp/rem" "$(cat "$tmp/answer")"
done
