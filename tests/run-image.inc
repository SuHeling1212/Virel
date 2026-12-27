run_image() {
    python3 - "$1" "$2" <<'PY'
import os,subprocess,sys,time,selectors
kernel,raw=sys.argv[1:]
expected=(raw.replace('\\n','\r\n')+'\r\n').encode()
cmd=['qemu-system-aarch64','-machine',os.environ.get('VIREL_QEMU_MACHINE','virt'),'-nodefaults','-cpu','cortex-a57','-smp',os.environ.get('VIREL_CPUS','1'),'-m','128M','-display','none','-serial','stdio','-monitor','none','-no-reboot','-kernel',kernel]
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
