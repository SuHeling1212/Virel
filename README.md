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
# Run on a machine with QEMU installed; not verified in the current cloud executor:
qemu-system-aarch64 -M virt -cpu cortex-a57 -m 128M -nographic -kernel build/kernel.elf
```

A deliberately small, dependency-free direct AArch64 encoder emits an ELF64 executable at 0x40080000 and uses QEMU virt PL011 at 0x09000000. LLVM integration remains a roadmap item; the bootstrap does not silently require it. The native subset supports exact compile-time integer/string/boolean values, `const`, compile-time `if`, `io.print`, `io.println`, and `hardware.halt`. All other executed statements and unsupported operations are rejected; the broader grammar is currently parse-only. This is not yet a general kernel compiler. The Python test is an independent instruction-subset tracer—not QEMU or hardware execution.
