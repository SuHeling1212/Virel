#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for grant in uart0 counter; do
    if ./virelc --target arm64-virt-runtime tests/fixtures/boot/check.vir -o "$tmp/bad" --allow-hardware "$grant"; then exit 1; fi
    test ! -e "$tmp/bad"
done
./virelc --target arm64-virt-runtime tests/fixtures/boot/check.vir -o "$tmp/board" --allow-hardware uart0,counter
python3 tests/check_elf.py "$tmp/board" 'true\ntrue\nA'
