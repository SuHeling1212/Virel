#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
"$root/vireledit" main.vir <<'END' >log
append import "lib.vir"
append io.println(greet())
open lib.vir
append func greet() { return "你好" }
save
use 1
delete 2
undo
redo
undo
quit
save
parse
build
build
quit
END
cat log
grep -q 'unsaved changes' log
python3 "$root/tests/check_elf.py" main.vir.elf '你好'
cmp main.vir.elf main.vir.1.elf
