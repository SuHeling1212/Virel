#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
mkdir -p build
exec ./virelc --target arm64-virt-runtime kernel/main.vir -o "${1:-build/kernel.elf}" \
    --mmu on --allow-hardware timer --opt-level 3 --neon off \
    --task-a "${2:-kernel/tasks/a.vir}" --task-b "${3:-kernel/tasks/b.vir}"
