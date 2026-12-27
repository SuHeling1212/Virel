#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cc=${VIREL_CROSS_CC:-aarch64-linux-gnu-gcc}
"$cc" -c -O2 -ffreestanding -mgeneral-regs-only -fno-asynchronous-unwind-tables -fno-unwind-tables -fno-stack-protector examples/abi/words.c -o "$tmp/words.o"
for bad in 'native.weighted(1)' 'native.invert(true)' 'native.missing()'; do
    echo "$bad" >"$tmp/test.vir"
    if ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/bad.elf" --native-object "$tmp/words.o"; then exit 1; fi
done
if ./virelc --target arm64-virt-runtime examples/abi/kernel.vir -o "$tmp/bad.elf"; then exit 1; fi
head -c 80 "$tmp/words.o" >"$tmp/short.o"
if ./virelc --target arm64-virt-runtime examples/abi/kernel.vir -o "$tmp/bad.elf" --native-object "$tmp/short.o"; then exit 1; fi
test ! -e "$tmp/bad.elf"
. ./tests/run-image.inc
    for mode in off on; do
        ./virelc --target arm64-virt-runtime examples/abi/kernel.vir -o "$tmp/abi.elf" --native-object "$tmp/words.o" --mmu "$mode" --opt-level 3
        run_image "$tmp/abi.elf" '385\n18446744073709551615\n0'
        echo 'native.invert(-1)' >"$tmp/negative.vir"
        ./virelc --target arm64-virt-runtime "$tmp/negative.vir" -o "$tmp/negative.elf" --native-object "$tmp/words.o" --mmu "$mode"
        run_image "$tmp/negative.elf" 'Virel trap: memory capability bounds, alignment or width violation'
    done
