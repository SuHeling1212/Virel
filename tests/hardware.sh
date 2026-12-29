#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
expected='true\nUART { name: uart0, func read, func write, func receive, func readable }\nA\ntrue\nfalse\ntrue\nfalse\nHardwareRegister { name: CNTVCT_EL0, func read }\ntrue\ntrue\ntrue\ntrue\nfalse\ntrue\ntrue\ntrue\ntrue\ntrue'
check() {
    ./virelc --target arm64-virt-runtime "$1" -o "$TMP/kernel.elf" --heap-bytes 4096 --allow-hardware uart0,counter
    python3 tests/check_elf.py "$TMP/kernel.elf" "$2"
}
check tests/fixtures/hardware/kernel.vir "$expected"
trapcase() {
    printf '%s\n' "$1" > "$TMP/trap.vir"
    check "$TMP/trap.vir" "${2:-Virel trap: hardware register access denied}"
}
trapcase 'd=device.get("uart0"); d.read(0)'
trapcase 'd=device.get("uart0"); d.write(24,1)'
trapcase 'd=device.get("uart0"); d.write(0,256)'
trapcase 'd=device.get("uart0"); d.read(18446744073709551615)' 'Virel trap: memory capability bounds, alignment or width violation'
trapcase 'd=device.get("uart0"); d.destroy(); d.write(0,65)' 'Virel trap: destroyed object reference'
trapcase 'r=hardware.register("CNTFRQ_EL0"); r.destroy(); r.read()' 'Virel trap: destroyed object reference'
trapcase 'func die(d) { d.destroy(); return 0 }; d=device.get("uart0"); d.write(die(d),65)' 'Virel trap: destroyed object reference'
reject() {
    printf '%s\n' "$1" > "$TMP/bad.vir"; shift
    rm -f "$TMP/bad.elf"
    if ./virelc --target arm64-virt-runtime "$TMP/bad.vir" -o "$TMP/bad.elf" "$@"; then
        echo 'Invalid hardware capability accepted' >&2; exit 1
    fi
    test ! -e "$TMP/bad.elf"
}
reject 'd=device.get("uart0")'
reject 'func hidden() { return device.get("uart0") }'
reject 'r=hardware.register("CNTVCT_EL0")' --allow-hardware uart0
reject 'd=device.get("uart0")' --allow-hardware counter
reject 'd=device.get("uart1")' --allow-hardware uart0
reject 'd=device.get(0x09000000)' --allow-hardware uart0
reject 's="uart0"; d=device.get(s)' --allow-hardware uart0
reject 'r=hardware.register("TTBR0_EL1")' --allow-hardware counter
reject 'r=hardware.register("CNTVCT_EL0"); r.write(1)' --allow-hardware counter
reject 'd=device.get("uart0"); io.println(d.address)' --allow-hardware uart0
reject 'd=device.get("uart0"); d.write(0,"a")' --allow-hardware uart0
reject 'd=device.get()' --allow-hardware uart0
reject 'io.println(1)' --allow-hardware arbitrary
reject 'io.println(1)' --allow-hardware uart0,uart0
reject 'io.println(1)' --allow-hardware uart0 --allow-hardware counter
echo 'Hardware capability suite passed.'
