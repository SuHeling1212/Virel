#!/bin/sh
# Use the same cross compiler as tests/abi.sh and opt as tests/optimizer.py.
set -eu
cd "$(dirname "$0")/.."
export VIREL_CLANG="${VIREL_CLANG:-clang-19}"
./tools/build-bootstrap.sh
./tests/abi.sh
./tests/contract.sh
./tests/boot-contract.sh
./tests/irq_registers.sh
for test in offsets branches window length_loop length_cow add_edges registers alloc_ranges nonleaf gaps leaf_gc dynamic_sum access aliases search_values math_integer math_views app_matrix soak guarded crosscheck workloads; do
    VIREL_TRACE_STEPS=20000000 python3 "tests/$test.py"
done
# Same inputs as workloads.py, timed separately on the host.
python3 tests/host_bench.py
./tests/kernel.sh
