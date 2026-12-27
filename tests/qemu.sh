#!/bin/sh
# Real emulation; do not report a pass when QEMU is absent.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
command -v qemu-system-aarch64 >/dev/null || { echo 'qemu-system-aarch64 is required' >&2; exit 1; }
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    target=$1; source=$2; expected=$3; shift 3
    case "$#" in
        2) case "$2" in
            [0-3]) set -- --heap-bytes "$1" --opt-level "$2";;
            *) set -- --heap-bytes "$1" --allow-hardware "$2";;
        esac;;
        1) set -- --heap-bytes "$1";;
        0) ;;
        *) exit 1;;
    esac
    if [ "${VIREL_QEMU_MMU:-off}" = on ] && [ "$target" = arm64-virt-runtime ]; then set -- "$@" --mmu on; fi
    ./virelc --target "$target" "$source" -o "$TMP/kernel.elf" "$@"
    run_image "$TMP/kernel.elf" "$expected"
}
run_image() {
    python3 - "$1" "$2" <<'PY'
import subprocess,sys,time,selectors
kernel,raw=sys.argv[1:]
expected=(raw.replace('\\n','\r\n')+'\r\n').encode()
cmd=['qemu-system-aarch64','-machine','virt','-nodefaults','-cpu','cortex-a57','-smp','1','-m','128M','-display','none','-serial','stdio','-monitor','none','-no-reboot','-kernel',kernel]
p=subprocess.Popen(cmd,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
try:
    sel=selectors.DefaultSelector();sel.register(p.stdout,selectors.EVENT_READ);data=bytearray();deadline=time.monotonic()+18
    while time.monotonic()<deadline and len(data)<len(expected):
        for key,_ in sel.select(max(0,deadline-time.monotonic())):
            import os
            chunk=os.read(key.fileobj.fileno(),65536)
            if not chunk: raise RuntimeError('QEMU exited early')
            data.extend(chunk)
        if not expected.startswith(data): raise AssertionError((bytes(data),expected))
    assert data==expected,(bytes(data),expected)
    print('Actual QEMU UART:',repr(bytes(data)))
finally:
    p.terminate()
    try: _,stderr=p.communicate(timeout=3)
    except subprocess.TimeoutExpired:
        p.kill();_,stderr=p.communicate()
    if stderr: print(stderr.decode(errors='replace').strip(),file=sys.stderr)
PY
}
check arm64-virt examples/hello-kernel.vir 'Hello from Virel!'
check arm64-virt-runtime examples/runtime-kernel.vir '40\n720\n42\n-9223372036854775808\ntrue\n4\n2'
check arm64-virt-runtime examples/modules/kernel.vir 'console initialized\n3\n42\n7\n6'
check arm64-virt-runtime examples/array-kernel.vir '[1, 9, 3]\n[5, 2, 3]\n3\n9\ntrue\ntrue\n[-8, -8, -8]\n13\n[]\n13\n[100, 9, 3]\n22'
printf '%s\n' 'a=[1]; a[-1]=2; io.println("must not execute")' > "$TMP/bounds.vir"
check arm64-virt-runtime "$TMP/bounds.vir" 'Virel trap: collection bounds or heap capacity violation'
# Exact full-arena allocation succeeds, then another allocation traps without wrapping.
printf '%s\n' 'a=array.fill(2097149,7); io.println(a[2097148]); b=[]' > "$TMP/exhaustion.vir"
check arm64-virt-runtime "$TMP/exhaustion.vir" '7\nVirel trap: collection bounds or heap capacity violation'
check arm64-virt-runtime examples/generics/kernel.vir '[1, 2]\n[8, 2]\n9\ntrue\ntrue\nfalse\nnot early\n[1, 2]\n17'
check arm64-virt-runtime examples/string-kernel.vir "$(python3 tests/string_expected.py)"
printf '%s\n' 's="a"; io.println(s[1])' > "$TMP/string-bounds.vir"
check arm64-virt-runtime "$TMP/string-bounds.vir" 'Virel trap: collection bounds or heap capacity violation'
printf '%s\n' 'io.println(string.fromCodePoint(55296))' > "$TMP/unicode.vir"
check arm64-virt-runtime "$TMP/unicode.vir" 'Virel trap: invalid Unicode scalar'
check arm64-virt-runtime examples/objects/kernel.vir "$(python3 tests/object_expected.py)"
printf '%s\n' 'class C { x=1 }; a=new C(); b=a; a.destroy(); io.println(b.x)' > "$TMP/object-stale.vir"
check arm64-virt-runtime "$TMP/object-stale.vir" 'Virel trap: destroyed object reference'
check arm64-virt-runtime examples/inheritance/kernel.vir "$(python3 tests/inheritance_expected.py)"
printf '%s\n' 'class A { func f() {} }; class B extends A {}; a=new A(); b=new B(); a=b; b.destroy(); a.f()' > "$TMP/stale-base.vir"
check arm64-virt-runtime "$TMP/stale-base.vir" 'Virel trap: destroyed object reference'

check arm64-virt-runtime examples/gc/kernel.vir '99\n123\n7\nfalse\nBox\nfalse' 4096
printf '%s\n' 'class Box { x=7 }; a=new Box(); b=a; a.destroy(); i=0; while i<50 { scratch=array.fill(90,i); i++ }; io.println(b.x)' > "$TMP/gc-stale.vir"
check arm64-virt-runtime "$TMP/gc-stale.vir" 'Virel trap: destroyed object reference' 4096
check arm64-virt-runtime examples/typed-arrays/kernel.vir "$(python3 tests/typed_array_expected.py)" 4096
printf '%s\n' 'a=[[1]]; a[0][1]=2' > "$TMP/nested-bounds.vir"
check arm64-virt-runtime "$TMP/nested-bounds.vir" 'Virel trap: collection bounds or heap capacity violation' 4096
check arm64-virt-runtime examples/maps/kernel.vir "$(python3 tests/map_expected.py)" 4096
printf '%s\n' 'a={"x":1}; io.println(a["b"])' > "$TMP/map-missing.vir"
check arm64-virt-runtime "$TMP/map-missing.vir" 'Virel trap: missing map key' 4096
check arm64-virt-runtime examples/maps/pressure.vir '{"x": 49, "a": 49, "b": 50, "c": 51, "d": 52}\ncdefghijklmnopqrstuvwxy' 4096
check arm64-virt-runtime examples/numbers/representation.vir "$(python3 tests/number_rep_expected.py)" 4096
check arm64-virt-runtime examples/numbers/wide.vir "$(python3 tests/wide_expected.py)" 16384
expected=$(python3 tests/wide_cases.py "$TMP/wide-random.vir")
check arm64-virt-runtime "$TMP/wide-random.vir" "$expected" 16384
check arm64-virt-runtime examples/numbers/division.vir "$(python3 tests/division_expected.py)" 16384
expected=$(python3 tests/division_cases.py "$TMP/div-random.vir")
check arm64-virt-runtime "$TMP/div-random.vir" "$expected" 16384
check arm64-virt-runtime examples/numbers/division-pressure.vir '25\n24\n340282366920938463463374607431768211456' 4096
printf '%s\n' 'a=340282366920938463463374607431768211457; io.println(a/2)' > "$TMP/div-inexact.vir"
check arm64-virt-runtime "$TMP/div-inexact.vir" '340282366920938463463374607431768211457/2'
check arm64-virt-runtime examples/numbers/rational.vir "$(python3 tests/rational_expected.py)"
expected=$(python3 tests/rational_cases.py "$TMP/rational-random.vir")
check arm64-virt-runtime "$TMP/rational-random.vir" "$expected" 32768
check arm64-virt-runtime examples/numbers/rational-pressure.vir 'true\n[20/3, 4, 20/7]\nBox { a: 21/10, values: [1/5, 3/10] }\ntrue\ntrue' 4096
printf '%s\n' 'x=0.5; y=0; io.println(x/y)' > "$TMP/rational-zero.vir"
check arm64-virt-runtime "$TMP/rational-zero.vir" 'Virel trap: integer, division or stack safety violation'
printf '%s\n' 'io.println(1/2); io.println(0.1+0.2==0.3); io.println(1==1.0)' > "$TMP/static-rational.vir"
check arm64-virt "$TMP/static-rational.vir" '1/2\ntrue\ntrue'
check arm64-virt-runtime examples/numbers/bitwise.vir "$(python3 tests/bitwise_expected.py)" 16384
expected=$(python3 tests/bitwise_cases.py "$TMP/bitwise-random.vir")
check arm64-virt-runtime "$TMP/bitwise-random.vir" "$expected" 32768
check arm64-virt-runtime examples/numbers/bitwise-pressure.vir '1020847100762815390390123822295304634426\n340282366920938463463374607431768211456\n-18446744073709551617' 4096
printf '%s\n' 'io.println(~1); io.println(1<<128); io.println((-3)>>1)' > "$TMP/static-bits.vir"
check arm64-virt "$TMP/static-bits.vir" '-2\n340282366920938463463374607431768211456\n-2'
check arm64-virt-runtime examples/memory/kernel.vir "$(python3 tests/memory_expected.py)" 4096
check arm64-virt-runtime examples/memory/pressure.vir '18446744073709551615\n123456789\ntrue\nfalse\ntrue\nfalse\ntrue' 4096
printf '%s\n' 'm=Memory.allocate(8); io.println(m.read(7,2))' > "$TMP/region-bounds.vir"
check arm64-virt-runtime "$TMP/region-bounds.vir" 'Virel trap: memory capability bounds, alignment or width violation'
printf '%s\n' 'm=Memory.allocate(8); b=m; m.destroy(); io.println(b.read(0))' > "$TMP/region-stale.vir"
check arm64-virt-runtime "$TMP/region-stale.vir" 'Virel trap: destroyed object reference'

check arm64-virt-runtime examples/hardware/kernel.vir 'true\nUART { name: uart0, func read, func write, func receive, func readable }\nA\ntrue\nfalse\ntrue\nfalse\nHardwareRegister { name: CNTVCT_EL0, func read }\ntrue\ntrue\ntrue\ntrue\nfalse\ntrue\ntrue\ntrue\ntrue\ntrue' 4096 uart0,counter
printf '%s\n' 'u=device.get("uart0"); u.write(24,1)' > "$TMP/uart-denied.vir"
check arm64-virt-runtime "$TMP/uart-denied.vir" 'Virel trap: hardware register access denied' 4096 uart0
printf '%s\n' 'r=hardware.register("CNTVCT_EL0"); r.destroy(); r.read()' > "$TMP/register-stale.vir"
check arm64-virt-runtime "$TMP/register-stale.vir" 'Virel trap: destroyed object reference' 4096 counter

for opt in 0 2; do
    check arm64-virt-runtime examples/optimization/kernel.vir '[1, 1, 1, 1]\n1\n[2/3, 2/3, 4/9, 2/3]\n[100000000000000000000, 100000000000000000000, 10000000000000000000000000000000000000000, 100000000000000000000]\n50\nVirel0\n4\n2' 16384 "$opt"
done

check arm64-virt-runtime examples/impact/kernel.vir 'true\n7\n9\n5\n1\n3\ntrue' 4096 counter

check arm64-virt-runtime examples/core/kernel.vir "$(python3 tests/core_expected.py)" 16384
expected=$(python3 tests/core_cases.py "$TMP/core-random.vir")
check arm64-virt-runtime "$TMP/core-random.vir" "$expected" 65536
printf '%s\n' 'x=math.sqrt(2)' > "$TMP/sqrt-inexact.vir"
check arm64-virt-runtime "$TMP/sqrt-inexact.vir" 'Virel trap: square root requires a nonnegative exact rational square'

check arm64-virt-runtime examples/array-library/kernel.vir "$(python3 tests/array_library_expected.py)" 16384
expected=$(python3 tests/array_library_cases.py "$TMP/array-library-random.vir")
check arm64-virt-runtime "$TMP/array-library-random.vir" "$expected" 65536
printf '%s\n' 'x=array.remove([],0)' > "$TMP/array-library-trap.vir"
check arm64-virt-runtime "$TMP/array-library-trap.vir" 'Virel trap: collection bounds or heap capacity violation'

check arm64-virt-runtime examples/text-library/kernel.vir "$(python3 tests/text_library_expected.py)" 16384
expected=$(python3 tests/text_library_cases.py "$TMP/text-library-random.vir")
check arm64-virt-runtime "$TMP/text-library-random.vir" "$expected" 65536
printf '%s\n' 'x=string.decode([237,160,128])' > "$TMP/text-library-trap.vir"
check arm64-virt-runtime "$TMP/text-library-trap.vir" 'Virel trap: invalid UTF-8 byte sequence'

if [ "${VIREL_QEMU_MMU:-off}" = on ]; then
    check arm64-virt-runtime examples/mmu/kernel.vir '3240\n123\n456\n0' 32768
    printf '%s\n' 'io.println("MMU probe unexpectedly returned")' > "$TMP/mmu-probe.vir"
    for probe in guard code-write unmapped heap-execute; do
        case "$probe" in
            guard) expected='Virel MMU fault: EC=37 FSC=7';;
            code-write) expected='Virel MMU fault: EC=37 FSC=14';;
            unmapped) expected='Virel MMU fault: EC=37 FSC=6';;
            heap-execute) expected='Virel MMU fault: EC=33 FSC=14';;
        esac
        ./virelc --target arm64-virt-runtime "$TMP/mmu-probe.vir" -o "$TMP/probe.elf" --mmu on --mmu-probe "$probe"
        run_image "$TMP/probe.elf" "$expected"
    done
fi

check arm64-virt-runtime examples/functions/kernel.vir "$(python3 tests/function_values_expected.py)" 16384
printf '%s\n' 'class C { x=1 }; func access(a) { return a.x }; c=new C(); c.destroy(); io.println(array.map([c],access))' > "$TMP/callback-stale.vir"
check arm64-virt-runtime "$TMP/callback-stale.vir" 'Virel trap: destroyed object reference'

./virelc --target arm64-virt-runtime examples/console/kernel.vir -o "$TMP/console.elf" --heap-bytes 4096 --allow-hardware uart0 --mmu "${VIREL_QEMU_MMU:-off}"
python3 tests/console_qemu.py "$TMP/console.elf" "$(python3 -c 'print("😀中文\r\nABC\nXYZ!".encode().hex())')" 'READY\n😀\n中文\nABC\n[88, 89, 90]\nraw:XYZ\n33'
./virelc --target arm64-virt-runtime examples/console/long-line.vir -o "$TMP/console.elf" --heap-bytes 4096 --mmu "${VIREL_QEMU_MMU:-off}"
python3 tests/console_qemu.py "$TMP/console.elf" "$(python3 -c 'print(("中"+"x"*100+"文\r\n\n").encode().hex())')" 'READY\n102\n中\n文\ntrue'
./virelc --target arm64-virt-runtime examples/console/poll.vir -o "$TMP/poll.elf" --allow-hardware uart0 --mmu "${VIREL_QEMU_MMU:-off}"
python3 tests/console_qemu.py "$TMP/poll.elf" 00 'READY\ntrue\n0\nfalse'
check arm64-virt-runtime examples/boot/check.vir 'true\ntrue\nA' 16384 uart0,counter
./virelc --target arm64-virt-runtime examples/boot/kernel.vir -o "$TMP/shell.elf" --mmu "${VIREL_QEMU_MMU:-off}" --allow-hardware uart0,counter --heap-bytes 32768
python3 tests/shell_qemu.py "$TMP/shell.elf"
check arm64-virt-runtime examples/tree/kernel.vir 'Tree { root: Node { value: 1, children: [Node { value: 7, children: [], func add }, Node { value: 7, children: [], func add }], func add } }\ntrue\nNode { value: 7, children: [Node { value: 1, children: [<cycle>, <cycle>], func add }], func add }\ntrue' 4096
check arm64-virt-runtime examples/arguments/kernel.vir '66\n55\n27' 4096
check arm64-virt-runtime examples/scalar/kernel.vir '50\n2' 4096 3
check arm64-virt-runtime examples/nullable/kernel.vir 'Node { next: null, value: 0 }\nfalse\nnull\ntrue\n12\nnull\n[null, Node { next: null, value: 12 }]\ntrue\nfalse\nfalse' 4096
echo 'class C { x=1 }; n=null(C); io.println(n.x)' > "$TMP/null.vir"
check arm64-virt-runtime "$TMP/null.vir" 'Virel trap: null object reference'
check arm64-virt-runtime examples/exceptions/kernel.vir 'ok\ncaught 故障\ninner!\ndone\n100' 4096
echo 'try { throw "first" } catch e { throw e+"!" }' >"$TMP/rethrow.vir"
check arm64-virt-runtime "$TMP/rethrow.vir" 'Virel uncaught: first!'
check arm64-virt-runtime examples/closures/kernel.vir '42\n[21, 22, 23]\n[func up, func down]\n6\n4\n8\n[5, 9]\n2\n0' 4096
check arm64-virt-runtime examples/transcendental/kernel.vir 'true\ntrue\ntrue\ntrue\ntrue\ntrue\ntrue\ntrue\ntrue\ntrue\n14142135623/10000000000\nln domain' 1048576
math_expected=$(python3 tests/math_oracle.py "$TMP/math.vir")
check arm64-virt-runtime "$TMP/math.vir" "$math_expected" 1048576
check arm64-virt-runtime examples/flow/kernel.vir '[42, 6]\n[42, 2]' 4096 3
check arm64-virt-runtime examples/escape/kernel.vir '42\nPoint { x: 7, y: 0 }' 4096 3
