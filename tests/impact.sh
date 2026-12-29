#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
compile() {
    out=$1; shift
    ./virelc --target arm64-virt-runtime tests/fixtures/impact/kernel.vir -o "$out" --allow-hardware counter "$@"
}
compile "$TMP/plain.elf"
compile "$TMP/graph.elf" --impact-report "$TMP/graph.tsv"
cmp "$TMP/plain.elf" "$TMP/graph.elf"
compile "$TMP/again.elf" --impact-report "$TMP/again.tsv" --opt-level 0
cmp "$TMP/graph.tsv" "$TMP/again.tsv"
python3 tests/check_elf.py "$TMP/graph.elf" 'true\n7\n9\n5\n1\n3\ntrue'
python3 - "$TMP/graph.tsv" <<'PY'
import sys
from collections import defaultdict,deque
rows=open(sys.argv[1]).read().splitlines()
assert rows[1]=='complete=true'
affected={row.split('\t')[1] for row in rows if row.startswith('affected\t')}
unmarked={row.split('\t')[1] for row in rows if row.startswith('unmarked\t')}
sources={row.split('\t')[1] for row in rows if row.startswith('source\t')}
assert any('hardware.register' in node for node in sources)
assert any('methodcall:read' in node for node in sources)
for name in ('input','dependent','conditional','recursiveValue'):
    assert 'entry::$m0$'+name in affected,name
for name in ('independent','effectOnly','constant','loop'):
    assert 'entry::$m0$'+name in unmarked,name
assert '$m0$touch/1::@effects' in affected
assert '$m0$touch/1::@return' in unmarked
assert 'entry::@effects' in affected
# Independent graph reachability oracle, including recursive cycles.
edges=defaultdict(set)
for row in rows:
    if row.startswith('edge\t'):
        _,a,b=row.split('\t');edges[a].add(b)
seen=set(sources);q=deque(sources)
while q:
    for y in edges[q.popleft()]:
        if y not in seen:seen.add(y);q.append(y)
assert seen==affected and not seen&unmarked
PY
compile "$TMP/zero.elf" --impact-report "$TMP/zero.tsv" --impact-budget 0
cmp "$TMP/plain.elf" "$TMP/zero.elf"
grep -q '^complete=false$' "$TMP/zero.tsv"
grep -q '^classification=unknown' "$TMP/zero.tsv"
if grep -Eq '^(affected|unmarked)' "$TMP/zero.tsv"; then exit 1; fi
if compile "$TMP/bad.elf" --impact-budget -1; then exit 1; fi
if compile "$TMP/bad.elf" --impact-report "$TMP/bad.elf"; then exit 1; fi
echo 'Impact graph suite passed.'
