#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
compile_object() {
    if [ -n "${VIREL_CROSS_CC:-}" ]; then
        "$VIREL_CROSS_CC" "$@"
    elif [ -n "${VIREL_CLANG:-}" ]; then
        "$VIREL_CLANG" --target=aarch64-none-elf "$@"
    else
        aarch64-linux-gnu-gcc "$@"
    fi
}
compile_object -c -O2 -ffreestanding -mgeneral-regs-only -fno-asynchronous-unwind-tables -fno-unwind-tables -fno-stack-protector tests/fixtures/abi/words.c -o "$tmp/words.o"
for bad in 'native.weighted(1)' 'native.invert(true)' 'native.missing()'; do
    echo "$bad" >"$tmp/test.vir"
    if ./virelc --target arm64-virt-runtime "$tmp/test.vir" -o "$tmp/bad.elf" --native-object "$tmp/words.o"; then exit 1; fi
done
if ./virelc --target arm64-virt-runtime tests/fixtures/abi/kernel.vir -o "$tmp/bad.elf"; then exit 1; fi
head -c 80 "$tmp/words.o" >"$tmp/short.o"
if ./virelc --target arm64-virt-runtime tests/fixtures/abi/kernel.vir -o "$tmp/bad.elf" --native-object "$tmp/short.o"; then exit 1; fi
test ! -e "$tmp/bad.elf"
. ./tests/run-image.inc
    for mode in off on; do
        ./virelc --target arm64-virt-runtime tests/fixtures/abi/kernel.vir -o "$tmp/abi.elf" --native-object "$tmp/words.o" --mmu "$mode" --opt-level 3
        run_image "$tmp/abi.elf" '385\n18446744073709551615\n0'
        echo 'native.invert(-1)' >"$tmp/negative.vir"
        ./virelc --target arm64-virt-runtime "$tmp/negative.vir" -o "$tmp/negative.elf" --native-object "$tmp/words.o" --mmu "$mode"
        run_image "$tmp/negative.elf" 'Virel trap: memory capability bounds, alignment or width violation'
    done
compile_object -c -O2 -ffreestanding -mgeneral-regs-only -fno-asynchronous-unwind-tables -fno-unwind-tables -fno-stack-protector tests/fixtures/abi/bridge.c -o "$tmp/bridge.o"
echo 'io.println(native.bridge(0)); io.println(native.tail(18446744073709551615))' >"$tmp/link.vir"
link(){
 ./virelc --target arm64-virt-runtime "$tmp/link.vir" -o "$tmp/link.elf" --mmu on --native-object "$tmp/bridge.o" "$@"
}
if link || link --native-object "$tmp/bridge.o"; then exit 1; fi
link --native-object "$tmp/words.o"
run_image "$tmp/link.elf" '0\n0'
echo 'io.println(native.signedWord(-9223372036854775808)); io.println(native.signedWord(9223372036854775807)); io.println(native.signedWord(-3)); native.signedWord(9223372036854775808)' >"$tmp/signed.vir"
./virelc --target arm64-virt-runtime "$tmp/signed.vir" -o "$tmp/signed" --native-object "$tmp/words.o" --mmu on
run_image "$tmp/signed" '-9223372036854775808\n9223372036854775807\n-3\nVirel trap: memory capability bounds, alignment or width violation'
