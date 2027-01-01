#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
./tools/build-bootstrap.sh >/dev/null
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --self-test
./virelc --target arm64-virt tests/fixtures/hello-kernel.vir -o "$TMP/hello.elf"
python3 tests/check_elf.py "$TMP/hello.elf" 'Hello from Virel!'
./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/runtime.elf"
python3 tests/check_elf.py "$TMP/runtime.elf" '40\n720\n42\n-9223372036854775808\ntrue\n4\n2'
./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/again.elf"
cmp "$TMP/runtime.elf" "$TMP/again.elf"
# The experimental EL1 heap must not silently accept a missing board ABI.
if ./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/no-board.elf" --kernel-heap on; then
  echo 'Kernel heap accepted without a native board' >&2; exit 1
fi
cat > "$TMP/edge.vir" <<'VIR'
func eight(a,b,c,d,e,f,g,h) { return a+b+c+d+e+f+g+h }
func echo(v) { return v }
x = 1
io.println(x++)
io.println(++x)
if x == 3 { io.println(1) } else { io.println(0) }
while (x > 0) { x--; if x == 1 { break } }
io.println(x)
io.println(eight(1,2,3,4,5,6,7,echo(8)))
y = -7
io.println(y*3)
io.println(y<0 and x==1)
io.println(y>0 and (y/0==0))
io.println(y<0 or (y/0==0))
VIR
./virelc --target arm64-virt-runtime "$TMP/edge.vir" -o "$TMP/edge.elf"
python3 tests/check_elf.py "$TMP/edge.elf" '1\n3\n1\n1\n36\n-21\ntrue\nfalse\ntrue'
checktrap() {
  printf '%s\n' "$1" > "$TMP/trap.vir"
  ./virelc --target arm64-virt-runtime "$TMP/trap.vir" -o "$TMP/trap.elf"
  python3 tests/check_elf.py "$TMP/trap.elf" 'Virel trap: integer, division or stack safety violation'
}
checktrap 'x=1; io.println(x/0)'
VIREL_TRACE_STEPS=8000000 checktrap 'func recurse(n) { if n<0 { return 0 }; return recurse(n+1) }; io.println(recurse(0))'
reject() {
  printf '%s\n' "$1" > "$TMP/bad.vir"
  rm -f "$TMP/bad.elf"
  if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then
    echo 'Invalid source accepted' >&2; exit 1
  fi
  test ! -e "$TMP/bad.elf"
}
reject 'io.println(x)'
reject 'if true { x=1 }; io.println(x)'
reject 'x=true; x=1'
reject 'func f(x) { if x>0 { return 1 } }; io.println(f(1))'
reject 'func f(a,a) { return a }; io.println(f(1,2))'
reject 'break'
reject 'x=[1,true,3]'
echo 'Runtime bootstrap suite passed (instruction tracer, not actual hardware).'

./tests/modules.sh

./tests/arrays.sh

./tests/generics.sh

./tests/strings.sh

./tests/objects.sh

./tests/inheritance.sh

./tests/gc.sh

./tests/typed_arrays.sh

./tests/maps.sh

./tests/number_rep.sh

./tests/wide.sh

./tests/division.sh

./tests/rational.sh

./tests/bitwise.sh

./tests/memory.sh

./tests/hardware.sh

./tests/optimization.sh

./tests/impact.sh

./tests/core.sh

./tests/array_library.sh

./tests/text_library.sh

./tests/mmu_options.sh

./tests/function_values.sh

./tests/console.sh
./tests/board.sh
./tests/tree.sh
./tests/arguments.sh
./tests/scalar.sh
./tests/nullable.sh
./tests/exceptions.sh
python3 tests/incremental.py
./tests/closures.sh
./tests/flow.sh
./tests/escape.sh
./tests/irq.sh
