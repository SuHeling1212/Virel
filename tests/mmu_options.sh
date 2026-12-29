#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/default.elf"
./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/off.elf" --mmu off
cmp "$TMP/default.elf" "$TMP/off.elf"
./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/on.elf" --mmu on
./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/again.elf" --mmu on
cmp "$TMP/on.elf" "$TMP/again.elf"
if cmp -s "$TMP/on.elf" "$TMP/off.elf"; then exit 1; fi
reject() {
    if ./virelc --target arm64-virt-runtime tests/fixtures/runtime-kernel.vir -o "$TMP/bad.elf" "$@"; then exit 1; fi
}
reject --mmu maybe
reject --mmu-probe guard
reject --mmu on --mmu-probe arbitrary
echo 'MMU option and deterministic build suite passed; actual permissions require QEMU tests.'
