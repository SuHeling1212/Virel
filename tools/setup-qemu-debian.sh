#!/bin/sh
# Optional Debian trixie amd64 user-space QA installation. Never runs dpkg install or sudo.
# Set VIREL_APT_CA to an explicitly trusted additional CA bundle if the host uses a proxy.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
D="$ROOT/build/qemu-download"
mkdir -p "$D/lists/partial" "$D/archives/partial" "$D/etc/empty" "$D/root" "$ROOT/build/qemu-bin"
touch "$D/status"
cat > "$D/sources.list" <<'SOURCES'
deb [signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] https://deb.debian.org/debian trixie main
deb [signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] https://deb.debian.org/debian-security trixie-security main
SOURCES
cat /etc/ssl/certs/ca-certificates.crt > "$D/ca-bundle.crt"
if [ -n "${VIREL_APT_CA:-}" ]; then cat "$VIREL_APT_CA" >> "$D/ca-bundle.crt"; fi
apt_local() {
    /usr/bin/apt-get -o Dir::Etc::sourcelist="$D/sources.list" -o Dir::Etc::sourceparts="$D/etc/empty" -o Dir::Etc::parts="$D/etc/empty" \
      -o Dir::State::lists="$D/lists" -o Dir::State::status="$D/status" -o Dir::Cache::archives="$D/archives" \
      -o Dir::Cache::pkgcache="$D/pkgcache.bin" -o Dir::Cache::srcpkgcache="$D/srcpkgcache.bin" -o APT::Sandbox::User="$(id -un)" \
      -o Acquire::Languages=none -o Acquire::https::CaInfo="$D/ca-bundle.crt" -o Acquire::Retries=1 "$@"
}
apt_local update -o APT::Update::Error-Mode=any
apt_local -o Debug::NoLocking=true -y --download-only --no-install-recommends install qemu-system-arm=1:10.0.13+ds-0+deb13u1
# APT verifies the signed index and the downloaded package hashes. No maintainer scripts are executed.
for f in "$D"/archives/*.deb; do dpkg-deb -x "$f" "$D/root"; done
(cd "$D/archives" && sha256sum ./*.deb) > "$D/package-sha256.txt"
cat > "$ROOT/build/qemu-bin/qemu-system-aarch64" <<'WRAPPER'
#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../qemu-download/root" && pwd)
exec "$ROOT/usr/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2" --library-path "$ROOT/usr/lib/x86_64-linux-gnu:$ROOT/lib/x86_64-linux-gnu" "$ROOT/usr/bin/qemu-system-aarch64" -L "$ROOT/usr/share/qemu" "$@"
WRAPPER
chmod +x "$ROOT/build/qemu-bin/qemu-system-aarch64"
"$ROOT/build/qemu-bin/qemu-system-aarch64" --version
printf 'Then run: PATH="%s/build/qemu-bin:$PATH" ./tests/qemu.sh\n' "$ROOT"
