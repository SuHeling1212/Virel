#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
python3 - "$t" <<'PY'
import sys
from pathlib import Path
from fractions import Fraction
p=Path(sys.argv[1])
code=['func pair(a,b) { io.println([a+b,a-b,a*b]); io.println(a<b); io.println(a==b) }']
answers=[]
values=[-2**62-1,-2**62,-2**62+1,-2**31,-1,0,1,2**31,2**62-1,2**62,Fraction(5,7)]
for a in values:
    for b in values:
        code.append(f'pair({a},{b})')
        answers.extend([f'[{a+b}, {a-b}, {a*b}]',str(a<b).lower(),str(a==b).lower()])
(p/'test.vir').write_text('\n'.join(code))
(p/'answer').write_text('\\n'.join(answers))
PY
./virelc --target arm64-virt-runtime "$t/test.vir" -o "$t/test" --opt-level 3
run_image "$t/test" "$(cat "$t/answer")"
