#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
reject(){
    echo "$1" >"$tmp/irq.vir"; shift
    if ./virelc --target arm64-virt-runtime "$tmp/irq.vir" -o "$tmp/f" "$@"; then exit 1; fi
    test ! -e "$tmp/f"
}
reject 'CPU.id()' --mmu on
reject 'Timer.arm(1)' --allow-hardware timer
reject 'Timer.arm(true)' --mmu on --allow-hardware timer
reject 'func hidden() { Timer.arm(1) }' --mmu on
reject 'Timer.interrupts(0)' --mmu on --allow-hardware timer
reject 'Timer.wait(false)' --mmu on --allow-hardware timer
reject 'Timer.waitDevice(1)' --mmu on --allow-hardware timer
