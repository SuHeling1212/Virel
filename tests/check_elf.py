"""Independent small instruction tracer for P2 emitted subset, not a hardware emulator."""
import struct, sys
from pathlib import Path
b = Path(sys.argv[1]).read_bytes()
assert b[:7] == b'\x7fELF\x02\x01\x01'
assert struct.unpack_from('<H', b, 18)[0] == 183
entry, phoff = struct.unpack_from('<QQ', b, 24)
typ, flags, off, va, pa, filesz, memsz, align = struct.unpack_from('<IIQQQQQQ', b, phoff)
assert typ == 1 and flags == 5 and va == pa == entry and filesz == memsz
assert off % align == va % align
reg = [0]*32
pc = entry
uart = 0x09000000
output = bytearray()
mmio = {}
wait_reads = 0
for step in range(100_000):
    assert va <= pc <= va+filesz-4 and pc % 4 == 0
    w, = struct.unpack_from('<I', b, off + pc - va)
    rd = w & 31
    rn = (w>>5)&31
    oldpc = pc
    pc += 4
    if w & 0xff800000 == 0xd2800000: # MOVZ
        reg[rd] = ((w>>5)&0xffff) << (16*((w>>21)&3))
    elif w & 0xff800000 == 0xf2800000: # MOVK
        shift = 16*((w>>21)&3)
        reg[rd] = (reg[rd] & ~(0xffff<<shift)) | (((w>>5)&0xffff)<<shift)
    elif w & 0xffc00000 == 0xb9000000: # STR W
        addr = reg[rn]+4*((w>>10)&0xfff)
        assert uart <= addr < uart+0x1000
        value = reg[rd]&0xffffffff
        if addr == uart:
            assert mmio[uart+0x30]&0x101==0x101
            output.append(value&255)
        else: mmio[addr]=value
    elif w & 0xffc00000 == 0xb9400000: # LDR W
        addr=reg[rn]+4*((w>>10)&0xfff)
        assert addr == uart+0x18
        # Exercise the FIFO-full branch, not just the fallthrough.
        reg[rd] = 0x20 if wait_reads%2==0 else 0
        wait_reads+=1
    elif w & 0xff000000 == 0x37000000: # TBNZ W
        bit=(w>>19)&31
        offset=(w>>5)&0x3fff
        if offset&0x2000: offset-=0x4000
        if reg[rd] & (1<<bit): pc=oldpc+4*offset
    elif w == 0xd503205f: # WFE, terminal bootstrap state
        break
    else: raise AssertionError(f'unsupported instruction {w:08x} at {oldpc:016x}')
else: raise AssertionError('instruction budget exhausted')
assert output == (sys.argv[2]+'\r\n').encode(), output
print('Instruction trace: emitted UART bytes =', repr(bytes(output)), '; FIFO-full branch exercised. No QEMU execution claimed.')
