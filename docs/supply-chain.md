# Supply-chain policy

- All project code maintained in this repository; no fetched dependencies in builds, no remote code execution scripts, no floating package dependencies.
- Bootstrap depends on the host Java 21 implementation; external toolchains or emulators, when used, are explicitly recorded and are not assumed to be trusted merely because the source is public.
- Future native compiler aims to reduce the bootstrap trust base, not claim its elimination. Independent reproducible builds and diverse bootstrap verification are future goals.
- Keep distribution artifacts and source separated. Record commands, dependency versions and test outcomes for each stage. Do not include credentials in files or commits.

The optional GitHub acceptance workflow uses no third-party GitHub Actions. Its runner retrieves the exact public project commit and uses official Ubuntu `qemu-system-arm` only for testing. The runner image and official package repositories are external trust roots; the job records tool versions (the test package is not pinned to a stale distro release). They are not linked into the Virel compiler or emitted kernel. A successful CI run is not a proof against all supply-chain attacks.

For the non-root Debian cloud executor, `tools/setup-qemu-debian.sh` downloads the explicitly selected QEMU version 10.0.13 via signed Debian APT repositories and extracts packages under ignored `build/` using `dpkg-deb -x` (no install and no maintainer scripts). The tested dependency set is recorded in `docs/qemu-debian-trixie.sha256`. Dependency versions may change with the repository; compare against the manifest for strict reproduction. TLS verification remains enabled. The script can accept an explicitly trusted proxy CA path, but no certificates or package binaries are committed.

## Optional ABI test

tests/abi.sh uses a separate AArch64 GCC only to compile the test fixture. The cloud test used Debian trixie amd64 gcc-14-aarch64-linux-gnu and cpp-14-aarch64-linux-gnu 14.2.0-19cross1, binutils-aarch64-linux-gnu 2.44-3, extracted using dpkg-deb after signed APT index verification. SHA-256 package hashes in that order:

    489acd3a7479d7e55c01e7f3af10176b70a99ec8c2230ba63cacdbcf2e6e0692
    6610dda7938376fefcbc3b49c81cd23c82e86411a488e4c9a69c082f2acd714e
    6e5a9be38121213dda42189a525db01aad4dc52194b577d7d73d659a5843ce6c

Run with VIREL_CROSS_CC=aarch64-linux-gnu-gcc-14 ./tests/abi.sh. Normal compiler builds have no GCC requirement. Code supplied by --native-object runs with the kernel's privileges and can bypass all language checks. Only explicitly trusted and reviewed objects may be linked. Structural checks do not validate machine code or enforce resource access.

O3 optionally invokes opt-19 from the compiler host PATH, or the executable named by VIREL_LLVM_OPT. Only use trusted host tools. Set VIREL_LLVM_OPT=off to avoid executing LLVM. The compiler checks the algebra of returned expressions independently. This does not sandbox the host executable. The acceptance workflow installs Ubuntu llvm-19 for differential tests.
