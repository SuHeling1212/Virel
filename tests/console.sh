#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes 4096 --allow-hardware uart0
    VIREL_TRACE_INPUT_HEX="$2" VIREL_TRACE_STEPS=4000000 python3 tests/check_elf.py "$TMP/kernel.elf" "$3"
}
check tests/fixtures/console/kernel.vir "$(python3 -c 'print("😀中文\r\nABC\nXYZ!".encode().hex())')" 'READY\n😀\n中文\nABC\n[88, 89, 90]\nraw:XYZ\n33'
check tests/fixtures/console/long-line.vir "$(python3 -c 'print(("中"+"x"*100+"文\r\n\n").encode().hex())')" 'READY\n102\n中\n文\ntrue'
casecode() {
    printf '%s\n' "$1" > "$TMP/case.vir"
    check "$TMP/case.vir" "$2" "$3"
}
casecode 'io.println(string.encode(io.readKey())); io.println(io.read(0)); io.write([0x41,0x42]); io.println("")' 1b '[27]\n[]\nAB'
casecode 'x=io.readKey()' c0 'Virel trap: invalid UTF-8 byte sequence'
casecode 'x=io.readLine()' eda0800a 'Virel trap: invalid UTF-8 byte sequence'
casecode 'io.write([65,256,66])' '' 'Virel trap: invalid byte value'
casecode 'x=io.read(-1)' '' 'Virel trap: collection bounds or heap capacity violation'
casecode 'd=device.get("uart0"); d.destroy(); d.receive()' '' 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf" --allow-hardware uart0,counter; then exit 1; fi
    test ! -e "$TMP/bad.elf"
}
reject 'x=io.read("1")'
reject 'io.write(1)'
reject 'io.write([true])'
reject 'io.readLine(1)'
reject 'd=hardware.register("CNTVCT_EL0"); d.receive()'
check tests/fixtures/console/poll.vir 00 'READY\ntrue\n0\nfalse'
casecode 'd=device.get("uart0"); io.println(d.readable())' '' 'false'
casecode 'd=device.get("uart0"); d.destroy(); d.readable()' '' 'Virel trap: destroyed object reference'
reject 'd=device.get("uart0"); d.readable(1)'
reject 'd=hardware.register("CNTVCT_EL0"); d.readable()'
echo 'Console suite passed.'
