#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes "${3:-4096}"
    python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/memory/kernel.vir "$(python3 tests/memory_expected.py)"
check tests/fixtures/memory/pressure.vir '18446744073709551615\n123456789\ntrue\nfalse\ntrue\nfalse\ntrue'
printf '%s\n' 'm=Memory.allocate(8,4096); m.write(0,8,123); io.println(m.read(0,8))' > "$TMP/align.vir"
VIREL_EXPECT_FIRST_STORE_ALIGNMENT=4096 check "$TMP/align.vir" '123' 16384
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "${2:-Virel trap: memory capability bounds, alignment or width violation}"
}
trapcase 'm=Memory.allocate(-1)'
trapcase 'm=Memory.allocate(8,3)'
trapcase 'm=Memory.allocate(8,8192)'
trapcase 'm=Memory.allocate(0); io.println(m.read(0))'
trapcase 'm=Memory.allocate(8); io.println(m.read(7,2))'
trapcase 'm=Memory.allocate(8); io.println(m.read(-1))'
trapcase 'm=Memory.allocate(8); io.println(m.read(0,3))'
trapcase 'm=Memory.allocate(8); m.write(0,1,256)'
trapcase 'm=Memory.allocate(8); m.write(0,8,18446744073709551616)'
trapcase 'm=Memory.allocate(8); m.write(0,1,-1)'
trapcase 'm=Memory.allocate(8); m.write(0,1,0.1)'
trapcase 'm=Memory.allocate(8); io.println(m.read(1/2))'
trapcase 'm=Memory.allocate(8); b=m; m.destroy(); io.println(b.read(0))' 'Virel trap: destroyed object reference'
trapcase 'class Box { mem=Memory.allocate(8); func die() { this.mem.destroy(); return 0 } }; b=new Box(); b.mem.write(b.die(),1)' 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf"; then
        echo 'Invalid memory capability accepted' >&2; exit 1
    fi
    test ! -e "$TMP/bad.elf"
}
reject 'm=Memory.allocate("8")'
reject 'm=Memory.allocate()'
reject 'm=Memory.allocate(8); io.println(m.address)'
reject 'm=Memory.allocate(8); m.read("0")'
reject 'm=Memory.allocate(8); m=1'
reject 'm=Memory.sizeOf(1)'
reject 'm=Memory.allocate(8); m.write(0)'
reject 'm=Memory.allocate(8); m.destroy(1)'
echo 'Memory region capabilities suite passed.'
