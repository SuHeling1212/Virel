#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
./virelc --target arm64-virt-runtime tests/fixtures/arguments/kernel.vir -o "$tmp/out"
python3 tests/check_elf.py "$tmp/out" '66\n55\n27'
for n in 64 65; do
    python3 - "$n" >"$tmp/test.vir" <<'PY'
import sys
n=int(sys.argv[1])
print('func f('+','.join('x'+str(i) for i in range(n))+'){ return x0+x7+x8+x63 }')
print('i=0; io.println(f('+','.join(['i++']*n)+')); io.println(i)')
PY
    if [ "$n" = 64 ]; then
        ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/large"
        python3 tests/check_elf.py "$tmp/large" '78\n64'
    elif ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/bad"; then exit 1; fi
done
