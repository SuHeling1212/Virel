#!/bin/sh
# 128 independently parsed modules, with eight functions per module.
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$tmp" <<'PY'
from pathlib import Path
import sys
d=Path(sys.argv[1])
imports=[]
body=['x=0']
for i in range(128):
    path=d/f'm{i}.vir'
    imports.append(f'import "{path.name}"')
    functions=[]
    for j in range(8):
        k=8*i+j
        functions.append(f'func f{k}(x) {{ return x+{k} }}')
        body.append(f'x=f{k}(x)')
    path.write_text('\n'.join(functions))
(d/'test.vir').write_text('\n'.join(imports+body+['io.println(x)']))
PY
for level in 0 3; do
    ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/test.elf" --mmu on --opt-level "$level"
    run_image "$tmp/test.elf" '523776'
done
