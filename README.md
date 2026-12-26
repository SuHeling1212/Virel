# Virel / 维瑞尔

Virel is an experimental native systems programming language descended from FCL and CilExec. The ultimate goal is a self-hosted ARM64 operating system with durable execution.

- [Language specification v0.1](docs/specification.zh-CN.md)
- [Compiler and system roadmap](docs/roadmap.zh-CN.md)
- [Supply-chain policy](docs/supply-chain.md)

The specification is a design target, not a claim that every feature is implemented. See the roadmap for actual milestones and tests.

## Bootstrap frontend

Requires Java 21 with `jdk.compiler`. No Maven/Gradle or third-party jars.

```sh
./virelc --self-test
./virelc --tokens examples/language.vir
./virelc --ast examples/language.vir
./virelc --parse examples/language.vir
```

`--parse` validates syntax only, not types or program safety.

## Experimental ARM64 bare-metal bootstrap (P2a)

```sh
mkdir -p build
./virelc --target arm64-virt examples/hello-kernel.vir -o build/kernel.elf
readelf -h -l build/kernel.elf
python3 tests/check_elf.py build/kernel.elf 'Hello from Virel!'
# Run on a machine with QEMU installed:
qemu-system-aarch64 -M virt -nodefaults -cpu cortex-a57 -m 128M -display none -serial stdio -monitor none -kernel build/kernel.elf
```

A deliberately small, dependency-free direct AArch64 encoder emits an ELF64 executable at 0x40080000 and uses QEMU virt PL011 at 0x09000000. LLVM integration remains a roadmap item; the bootstrap does not silently require it. The native subset supports exact compile-time integer/string/boolean values, `const`, compile-time `if`, `io.print`, `io.println`, and `hardware.halt`. All other executed statements and unsupported operations are rejected; the broader grammar is currently parse-only. This is not yet a general kernel compiler. The Python test is an independent instruction-subset tracer—not QEMU or hardware execution.

## P2b: checked native runtime subset

```sh
./virelc --target arm64-virt-runtime examples/runtime-kernel.vir -o build/runtime.elf
./tests/runtime.sh
```

This target adds runtime integer/boolean locals, assignment, if/else, while, C-style for, break/continue, function calls (up to eight integer arguments), return values, recursion, short-circuit boolean expressions, UART decimal formatting, and guarded stack frames. A separate legacy `arm64-virt` target remains for compile-time-only bootstraps. The runtime is **not yet full Virel**: current integers at runtime are checked signed 64-bit, exact out-of-range constants are rejected and overflow/non-integer division trap instead of silently producing incorrect results. P3 must replace this restriction with arbitrary precision; negative modulo, dynamic strings, general arrays/maps, class objects and hardware capabilities are pending. The test runner verifies emitted instructions with a small independent tracer and negative cases; it does not substitute for actual QEMU/physical hardware.

`./tests/qemu.sh` requires `qemu-system-aarch64` and performs actual virtual-machine boot/UART acceptance for both native targets. The GitHub workflow uses the exact commit, has read-only permissions, no third-party actions, and records the official Ubuntu QEMU test package/version. A successful instruction trace is not treated as a QEMU pass.

Local genuine boot validation passed with isolated QEMU 10.0.13 on the cloud executor. On Debian trixie amd64 without root, `tools/setup-qemu-debian.sh` installs the pinned test emulator under ignored `build/` via signed APT downloads; the tested package hashes are recorded separately. Then run `PATH="$PWD/build/qemu-bin:$PATH" ./tests/qemu.sh`. The script is optional, not a compiler dependency.


## P2c: static module linking

```sh
./virelc --target arm64-virt-runtime examples/modules/kernel.vir -o build/modules.elf
./tests/modules.sh
```

Local `import` exposes the referenced file's public functions/constants without running its top-level statements. `include` exposes the same definitions and runs top-level statements once per physical file, in source order. Nested namespaces and name/arity overloads are resolved statically. Private definitions are file-local (namespace-private definitions are additionally limited to that namespace and descendants). No implicit re-export, no mutable globals shared across functions, no executable statements in namespaces, no dynamic loader, no arbitrary filesystem or network resolution. Paths are relative to the declaring file, restricted to the entry file directory tree including symlink checks. Duplicate definitions, ambiguous imports and module cycles are errors. Function bodies of imported modules are compiled even if unused.


## P3a: checked integer arrays

```sh
./virelc --target arm64-virt-runtime examples/array-kernel.vir -o build/array.elf
./tests/arrays.sh
```

Native homogeneous integer arrays support literal construction, `array.fill(length, integer)`, zero-based indexing, checked index assignment/compound assignment, `#array`, structural equality, foreach snapshot iteration and printing actual contents. Array assignment uses value semantics: a mutation copies the immutable backing allocation before publishing the new value. No source-visible pointer or integer-to-reference conversion exists. Allocation checks length, overflow and remaining capacity; negative/out-of-bounds indexing and exhausted allocation trap. The initial private array arena is 16 MiB, separate from code and stack, without reclamation yet. This is a deliberately bounded bootstrap, **not** an MMU/process isolation or garbage-collection implementation. Function arguments/returns remain i64-only; heterogeneous/nested arrays, maps, reference objects, arbitrary precision and automatic heap reclamation are still pending.
