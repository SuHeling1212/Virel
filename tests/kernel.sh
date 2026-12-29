#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export VIREL_QEMU_MACHINE=virt,gic-version=3
./kernel/build.sh "$tmp/normal"
run_image "$tmp/normal" 'EL1 supervisor\ntimer ready\nlocal\nguest\nAB\n0\n0\nidle'
echo 'io.readKey()' > "$tmp/fault.vir"
./kernel/build.sh "$tmp/isolated" "$tmp/fault.vir"
run_image "$tmp/isolated" 'EL1 supervisor\ntimer ready\nlocal\nguest\nB\n36\n0\nidle'
