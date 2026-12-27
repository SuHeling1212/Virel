import os,subprocess,tempfile
from pathlib import Path
with tempfile.TemporaryDirectory() as directory:
    root=Path(directory)
    entry,lib,out,cold=[root/n for n in ['app.vir','lib.vir','app.elf','cold.elf']]
    entry.write_text('import "lib.vir"; io.println(f())')
    lib.write_text('func f(){return 1}')
    stamp=lib.stat()
    p=subprocess.Popen(['./virelc','--incremental',entry,'-o',out],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True)
    def build(expected):
        p.stdin.write('build\n')
        p.stdin.flush()
        result=p.stdout.readline().strip()
        assert result.startswith(expected),(result,expected)
        print(result)
        if expected.startswith('ok'):
            subprocess.run(['./virelc','--target','arm64-virt-runtime',entry,'-o',cold],check=True,stdout=subprocess.DEVNULL)
            assert out.read_bytes()==cold.read_bytes()
    try:
        build('ok parsed=2 reused=0 image=built')
        build('ok parsed=0 reused=2 image=reused')
        first=out.read_bytes()
        lib.write_text('func f(){return 2}')
        os.utime(lib,ns=(stamp.st_atime_ns,stamp.st_mtime_ns))
        build('ok parsed=1 reused=1 image=built')
        assert first!=out.read_bytes()
        last=out.read_bytes()
        lib.write_text('func f(){return 2+}')
        build('error')
        assert last==out.read_bytes()
        lib.unlink()
        build('error')
        entry.write_text('io.println(3)')
        build('ok parsed=1 reused=0 image=built')
        subprocess.run(['python3','tests/check_elf.py',out,'3'],check=True)
    finally:
        p.stdin.close()
        assert p.wait(timeout=10)==0
