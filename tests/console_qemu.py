import os,selectors,subprocess,sys,time
kernel,hex_input,raw=sys.argv[1:]
expected=(raw.replace(r'\n','\r\n')+'\r\n').encode()
ready=b'READY\r\n'
assert expected.startswith(ready)
p=subprocess.Popen(['qemu-system-aarch64','-machine','virt','-nodefaults','-cpu','cortex-a57','-smp','1','-m','128M','-display','none','-serial','stdio','-monitor','none','-no-reboot','-kernel',kernel],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
try:
    selector=selectors.DefaultSelector()
    selector.register(p.stdout,selectors.EVENT_READ)
    data=bytearray()
    def read_until(target):
        deadline=time.monotonic()+18
        while len(data)<len(target) and time.monotonic()<deadline:
            for key,_ in selector.select(max(0,deadline-time.monotonic())):
                chunk=os.read(key.fileobj.fileno(),65536)
                if not chunk: raise RuntimeError("QEMU exited before expected console output")
                data.extend(chunk)
            assert target.startswith(data),(bytes(data),target)
        assert data==target,(bytes(data),target)
    read_until(ready)
    p.stdin.write(bytes.fromhex(hex_input));p.stdin.flush()
    read_until(expected)
    print("Actual QEMU UART input/output:",repr(bytes(data)))
finally:
    p.terminate()
    try:p.wait(timeout=3)
    except subprocess.TimeoutExpired:p.kill();p.wait()
