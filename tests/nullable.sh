#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
compile() {
    ./virelc --target arm64-virt-runtime "$1" -o "$tmp/test" --heap-bytes 4096 --opt-level 3
}
compile tests/fixtures/nullable/kernel.vir
python3 tests/check_elf.py "$tmp/test" 'Node { next: null, value: 0 }\nfalse\nnull\ntrue\n12\nnull\n[null, Node { next: null, value: 12 }]\ntrue\nfalse\nfalse'
for stmt in 'x.v=1' 'io.println(x.v)' 'x.f()' 'x.destroy()' 'x.v++'; do
    echo "class C { v=1; func f(){} }; x=null(C); $stmt" > "$tmp/t.vir"
    compile "$tmp/t.vir"
    python3 tests/check_elf.py "$tmp/test" 'Virel trap: null object reference'
done
for stmt in 'x=null(Missing)' 'x=1; x=null' 'x=null+1' 'x=null(C); x=true' 'x=null(1)' 'x=null(C,C)' 'x=null; x=new C()'; do
    echo "class C {}; $stmt" > "$tmp/t.vir"
    rm -f "$tmp/test"
    if compile "$tmp/t.vir"; then exit 1; fi
    test ! -e "$tmp/test"
done
