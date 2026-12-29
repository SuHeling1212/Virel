#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
compile() {
    ./virelc --target arm64-virt-runtime "$1" -o "$tmp/f" --heap-bytes 4096
}
compile tests/fixtures/closures/kernel.vir
python3 tests/check_elf.py "$tmp/f" '42\n[21, 22, 23]\n[func up, func down]\n6\n4\n8\n[5, 9]\n2\n0'
check() {
    echo "$1" > "$tmp/test.vir"
    compile "$tmp/test.vir"
    VIREL_TRACE_STEPS=4000000 python3 tests/check_elf.py "$tmp/f" "$2"
}
check 'class C { x=2 }; func get(c) { return c.x }; a=new C(); f=bind(get,a); a.x=7; i=0; while i<80 { s=array.fill(64,i); i++ }; io.println(f()); a.destroy(); f()' '7\nVirel trap: destroyed object reference'
check 'func f(a,b,c,d,e,g,h,i,j) { return a+i+j }; fn=bind(f,1,2,3,4,5,6,7,8); io.println(array.map([1,2],fn))' '[10, 11]'
check 'func big(min,x){ return x>min }; limit=2; pred=bind(big,limit); limit=99; io.println(array.filter([1,2,3],pred))' '[3]'
for bad in 'f=bind(1,2)' 'f=bind(a)' 'f=bind(a,1,2)' 'f=bind(a,2); f(1)' 'ops=[a,b]; ops[0](1)'; do
    echo "func a(x) { return x }; func b(x) { return true }; $bad" > "$tmp/test.vir"
    if compile "$tmp/test.vir"; then exit 1; fi
done
