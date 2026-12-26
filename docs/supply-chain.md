# Supply-chain policy

- All project code maintained in this repository; no fetched dependencies in builds, no remote code execution scripts, no floating package dependencies.
- Bootstrap depends on the host Java 21 implementation; external toolchains or emulators, when used, are explicitly recorded and are not assumed to be trusted merely because the source is public.
- Future native compiler aims to reduce the bootstrap trust base, not claim its elimination. Independent reproducible builds and diverse bootstrap verification are future goals.
- Keep distribution artifacts and source separated. Record commands, dependency versions and test outcomes for each stage. Do not include credentials in files or commits.

The optional GitHub acceptance workflow uses no third-party GitHub Actions. Its runner retrieves the exact public project commit and uses official Ubuntu `qemu-system-arm` only for testing. The runner image and official package repositories are external trust roots; the job records tool versions (the test package is not pinned to a stale distro release). They are not linked into the Virel compiler or emitted kernel. A successful CI run is not a proof against all supply-chain attacks.

For the non-root Debian cloud executor, `tools/setup-qemu-debian.sh` downloads the explicitly selected QEMU version 10.0.13 via signed Debian APT repositories and extracts packages under ignored `build/` using `dpkg-deb -x` (no install and no maintainer scripts). The tested dependency set is recorded in `docs/qemu-debian-trixie.sha256`. Dependency versions may change with the repository; compare against the manifest for strict reproduction. TLS verification remains enabled. The script can accept an explicitly trusted proxy CA path, but no certificates or package binaries are committed.
