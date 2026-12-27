import os, re, selectors, subprocess, sys, time

cmd = ['qemu-system-aarch64','-machine','virt,gic-version=3','-nodefaults',
       '-cpu','cortex-a57','-smp','1','-m','128M','-display','none',
       '-serial','stdio','-monitor','none','-no-reboot','-kernel',sys.argv[1]]
p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
sel = selectors.DefaultSelector()
sel.register(p.stdout, selectors.EVENT_READ)

def exchange(keys, pattern, end=b'> '):
    if keys:
        p.stdin.write(keys)
        p.stdin.flush()
    deadline = time.monotonic()+8
    data = b''
    while not data.endswith(end):
        if not sel.select(max(0,deadline-time.monotonic())):
            raise TimeoutError(data)
        block = os.read(p.stdout.fileno(),4096)
        if not block or len(data)>4096:
            raise RuntimeError(data)
        data += block
    result = re.fullmatch(pattern+re.escape(end),data)
    assert result, (keys,data,pattern)
    return result

try:
    exchange(b'',b'Virel / ARM64 / tty0\r\n')
    exchange(b'help\r\n',b'help\r\nhelp echo uptime page halt\r\n')
    exchange(b'echx\x7fo test\n', b'echx\x08 \x08o test\r\ntest\r\n')
    exchange(b'x\x15page\r',b'x\x08 \x08page\r\n4096 bytes\r\n')
    exchange(b'no\n',b'no\r\nunknown command\r\n')
    exchange(b'halt\xff\n', b'halt\x07\r\ninvalid input\r\n')
    exchange(b'halt'+b' '*125+b'\n', b'halt {124}\x07\r\ninvalid input\r\n')
    def uptime():
        return int(exchange(b'uptime\n',rb'uptime\r\n([0-9]+) ms\r\n').group(1))
    start = uptime()
    for i in range(40):
        exchange(b'echo alive\n',b'echo alive\r\nalive\r\n')
    finish = uptime()
    assert finish >= start
    exchange(b'halt\r',b'halt\r\n',b'halted\r\n')
    print('Shell passed, elapsed readings in ms',start,finish)
finally:
    p.terminate()
    try: p.wait(timeout=3)
    except subprocess.TimeoutExpired:
        p.kill()
        p.wait()
