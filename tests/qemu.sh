#!/bin/sh
# Real emulation; do not report a pass when QEMU is absent.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"
command -v qemu-system-aarch64 >/dev/null || { echo 'qemu-system-aarch64 is required' >&2; exit 1; }
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT HUP INT TERM
check() {
    target=$1; source=$2; expected=$3
    ./virelc --target "$target" "$source" -o "$TMP/kernel.elf"
    python3 - "$TMP/kernel.elf" "$expected" <<'PY'
import subprocess,sys,time,selectors
kernel,raw=sys.argv[1:]
expected=(raw.replace('\\n','\r\n')+'\r\n').encode()
cmd=['qemu-system-aarch64','-machine','virt','-nodefaults','-cpu','cortex-a57','-smp','1','-m','128M','-display','none','-serial','stdio','-monitor','none','-no-reboot','-kernel',kernel]
p=subprocess.Popen(cmd,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
try:
    sel=selectors.DefaultSelector();sel.register(p.stdout,selectors.EVENT_READ);data=bytearray();deadline=time.monotonic()+18
    while time.monotonic()<deadline and len(data)<len(expected):
        for key,_ in sel.select(max(0,deadline-time.monotonic())):
            import os
            chunk=os.read(key.fileobj.fileno(),65536)
            if not chunk: raise RuntimeError('QEMU exited early')
            data.extend(chunk)
        if not expected.startswith(data): raise AssertionError((bytes(data),expected))
    assert data==expected,(bytes(data),expected)
    print('Actual QEMU UART:',repr(bytes(data)))
finally:
    p.terminate()
    try: _,stderr=p.communicate(timeout=3)
    except subprocess.TimeoutExpired:
        p.kill();_,stderr=p.communicate()
    if stderr: print(stderr.decode(errors='replace').strip(),file=sys.stderr)
PY
}
check arm64-virt examples/hello-kernel.vir 'Hello from Virel!'
check arm64-virt-runtime examples/runtime-kernel.vir '40\n720\n42\n-9223372036854775808\ntrue\n4\n2'
check arm64-virt-runtime examples/modules/kernel.vir 'console initialized\n3\n42\n7\n6'
