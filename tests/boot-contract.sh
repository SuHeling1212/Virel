#!/bin/sh
# Time slicing, peer isolation and kernel memory in one cold boot.
set -eu
cd "$(dirname "$0")/.."
. tests/run-image.inc
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
d=tests/boot-contract
for level in 0 3; do
    ./virelc --target arm64-virt-runtime "$d/supervisor.vir" -o "$tmp/boot" \
        --mmu on --allow-hardware timer --opt-level "$level" \
        --task-a "$d/busy.vir" --task-b "$d/peer.vir"
    VIREL_QEMU_MACHINE=virt,gic-version=3 run_image "$tmp/boot" '1\n0\ntrue\n1\n2\n1\n2\n1\n3\n18446744073709551615\nfalse'
done
