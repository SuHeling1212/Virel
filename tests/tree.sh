#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
compile() {
    ./virelc --target arm64-virt-runtime "$1" -o "$tmp/tree" --heap-bytes 4096
}
compile tests/fixtures/tree/kernel.vir
python3 tests/check_elf.py "$tmp/tree" 'Tree { root: Node { value: 1, children: [Node { value: 7, children: [], func add }, Node { value: 7, children: [], func add }], func add } }\ntrue\nNode { value: 7, children: [Node { value: 1, children: [<cycle>, <cycle>], func add }], func add }\ntrue'
echo 'namespace graph { class Leaf { nodes=array.empty(Leaf) } }' > "$tmp/lib.vir"
echo 'import "lib.vir"; a=array.empty(graph.Leaf); x=new graph.Leaf(); x.nodes=array.append(a,x); i=0; while i<80 { scratch=array.fill(64,i); i++ }; io.println(x.nodes[0]==x); io.println(#a)' > "$tmp/test.vir"
compile "$tmp/test.vir"
python3 tests/check_elf.py "$tmp/tree" 'true\n0'
for bad in 'array.empty()' 'array.empty(Missing)' 'array.empty(1)' 'array.empty(new N())' 'array.append(array.empty(N),1)' 'array.empty(N,N)'; do
    echo "class N {}; a=$bad" > "$tmp/test.vir"
    rm -f "$tmp/tree"
    if compile "$tmp/test.vir"; then exit 1; fi
    test ! -e "$tmp/tree"
done
