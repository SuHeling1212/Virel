#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
compile() {
    ./virelc --target arm64-virt-runtime "$1" -o "$tmp/e" --heap-bytes 4096 --opt-level "$level"
}
check() {
    echo "$1" > "$tmp/t.vir"
    compile "$tmp/t.vir"
    VIREL_TRACE_STEPS=4000000 python3 tests/check_elf.py "$tmp/e" "$2"
}
for level in 0 3; do
    compile tests/fixtures/exceptions/kernel.vir
    python3 tests/check_elf.py "$tmp/e" 'ok\ncaught 故障\ninner!\ndone\n100'
    check 'func f() { try { return 3 } catch x { return 4 } }; io.println(f()); throw "unhandled"' '3\nVirel uncaught: unhandled'
    check 'try { x=[1]; io.println(x[1]) } catch e { io.println("unsafe") }' 'Virel trap: collection bounds or heap capacity violation'
    check 'func f(x) { if x==2 { throw "stop" }; return x }; try { io.println(array.map([1,2],f)) } catch msg { io.println(msg) }; io.println(array.map([3,4],f))' 'stop\n[3, 4]'
    check 'i=0; while i<60 { try { tmp=array.fill(100,i); throw "pass"+string(i) } catch msg { if i==59 { io.println(msg) } }; i++ }' 'pass59'
done
for bad in 'throw 3' 'try { throw true } catch e {}' 'try {} catch e {}; io.println(e)' 'try { x=1; throw "!" } catch e { io.println(x) }'; do
    echo "$bad" >"$tmp/t.vir"
    rm -f "$tmp/e"
    if compile "$tmp/t.vir"; then exit 1; fi
    test ! -e "$tmp/e"
done
