"""Small independent instruction-subset tracer, not QEMU or real hardware."""
import os, struct, sys
from collections import deque
from pathlib import Path

def signed(x,bits=64):
    x &= (1<<bits)-1
    return x-(1<<bits) if x&(1<<(bits-1)) else x
MASK=(1<<64)-1

def trace(path):
    b=Path(path).read_bytes()
    assert b[:7]==b'\x7fELF\x02\x01\x01'
    assert struct.unpack_from('<H',b,18)[0]==183
    entry,phoff=struct.unpack_from('<QQ',b,24)
    typ,flags,off,va,pa,filesz,memsz,align=struct.unpack_from('<IIQQQQQQ',b,phoff)
    assert typ==1 and flags==5 and va==pa==entry and filesz==memsz
    assert off%align==va%align and off+filesz<=len(b)
    reg=[0]*31; sp=0; pc=entry; output=bytearray(); mmio={}; stack={}; wait_reads=0
    nzcv=[False]*4; first_byte_store=True
    rx=deque(bytes.fromhex(os.environ.get("VIREL_TRACE_INPUT_HEX","")))
    def read(r,stackreg=False): return (sp if stackreg else 0) if r==31 else reg[r]
    def write(r,v,stackreg=False):
        nonlocal sp
        v&=MASK
        if r==31:
            if stackreg: sp=v
        else: reg[r]=v
    def arithmetic(l,r,subtract,setflags):
        exact=l-r if subtract else l+r
        value=exact&MASK
        if setflags:
            sx=signed(l)-signed(r) if subtract else signed(l)+signed(r)
            nzcv[:]=[bool(value>>63),value==0,l>=r if subtract else exact>MASK,not(-(1<<63)<=sx<(1<<63))]
        return value
    def cond(c):
        n,z,carry,v=nzcv
        return (z,not z,carry,not carry,n,not n,v,not v,carry and not z,not carry or z,n==v,n!=v,not z and n==v,z or n!=v,True,True)[c]
    for _ in range(int(os.environ.get("VIREL_TRACE_STEPS","1000000"))):
        assert va<=pc<=va+filesz-4 and pc%4==0,hex(pc)
        w,=struct.unpack_from('<I',b,off+pc-va);rd=w&31;rn=(w>>5)&31;rm=(w>>16)&31;ra=(w>>10)&31;oldpc=pc;pc+=4
        if w&0xff800000==0xd2800000: write(rd,((w>>5)&0xffff)<<(16*((w>>21)&3))) # MOVZ
        elif w&0xff800000==0xf2800000: # MOVK
            shift=16*((w>>21)&3);write(rd,(read(rd)&~(0xffff<<shift))|(((w>>5)&0xffff)<<shift))
        elif w&0xffc00000 in (0x39000000,0x39400000): # STRB/LDRB private heap bytes
            addr=read(rn,True)+((w>>10)&0xfff);assert 0x42000000<=addr<0x43000000,hex(addr)
            word=addr&~7;shift=(addr&7)*8
            if w&0xffc00000==0x39000000:
                if first_byte_store:
                    align=int(os.environ.get("VIREL_EXPECT_FIRST_STORE_ALIGNMENT","1"));assert addr%align==0,(hex(addr),align);first_byte_store=False
                stack[word]=(stack.get(word,0)&~(255<<shift))|((read(rd)&255)<<shift)
            else: write(rd,(stack.get(word,0)>>shift)&255)
        elif w&0xffc00000==0xb9000000: # STR W MMIO
            addr=read(rn,True)+4*((w>>10)&0xfff);assert 0x09000000<=addr<0x09001000
            v=read(rd)&0xffffffff
            if addr==0x09000000:
                assert mmio[0x09000030]&0x101==0x101;output.append(v&255)
            else: mmio[addr]=v
        elif w&0xffc00000==0xb9400000: # LDR W MMIO
            addr=read(rn,True)+4*((w>>10)&0xfff)
            if addr==0x09000018:
                write(rd,(0x20 if wait_reads%2==0 else 0)|(0 if rx else 0x10));wait_reads+=1
            elif addr==0x09000000:
                assert rx,"UART receive without input";write(rd,rx.popleft())
            else: raise AssertionError(("unsupported MMIO read",hex(addr)))
        elif w in (0xa9007bfd,0xa8c17bfd): # frame pointer and link register
            addr=read(31,True)
            assert 0x40f00000<=addr<=0x41000000-16 and addr%16==0,hex(addr)
            if w==0xa9007bfd:
                stack[addr],stack[addr+8]=read(29),read(30)
            else:
                write(29,stack[addr]);write(30,stack[addr+8]);write(31,addr+16,True)
        elif w&0xffffffe0==0xa9007fe0: # STP Xt,XZR,[SP]
            addr=read(31,True)
            assert 0x40f00000<=addr<=0x41000000-16 and addr%16==0,hex(addr)
            stack[addr]=read(rd)
            stack[addr+8]=0
        elif (w&0xffc00000) in (0xf9000000,0xf9400000): # STR/LDR X stack
            addr=read(rn,True)+8*((w>>10)&0xfff);assert (0x40f00000<=addr<0x41000000 or 0x42000000<=addr<0x43040008 or 0x44000000<=addr<0x44800000) and addr%8==0,hex(addr)
            if w&0xffc00000==0xf9000000: stack[addr]=read(rd)
            else: write(rd,stack.get(addr,0)) # QEMU RAM initially zero; conservative stack scan includes padding.
        elif w&0xff000000==0x37000000: # TBNZ W
            if read(rd)&(1<<((w>>19)&31)): pc=oldpc+4*signed((w>>5)&0x3fff,14)
        elif w&0x7c000000==0x14000000: # B/BL
            if w>>31: write(30,pc)
            pc=oldpc+4*signed(w&0x03ffffff,26)
        elif w&0xff000010==0x54000000: # B.cond
            if cond(w&15): pc=oldpc+4*signed((w>>5)&0x7ffff,19)
        elif w&0xfffffc1f==0xd65f0000: pc=read(rn) # RET
        elif w&0xff800000 in (0x91000000,0xd1000000): # ADD/SUB immediate incl optional LSL #12 and SP
            imm=((w>>10)&0xfff)<<(12 if w&0x00400000 else 0)
            write(rd,arithmetic(read(rn,True),imm,bool(w&0x40000000),False),True)
        elif w&0xffc00000==0xf1000000: # SUBS immediate / CMP
            write(rd,arithmetic(read(rn,True),(w>>10)&0xfff,True,True))
        elif w&0xffe00000==0x8b000000: # ADD Xd, Xn, Xm, LSL #imm6
            write(rd,read(rn)+(read(rm)<<((w>>10)&63)))
        elif w&0xffe0fc00 in (0xab000000,0xeb000000,0xcb000000): # ADDS/SUBS/SUB reg
            write(rd,arithmetic(read(rn),read(rm),bool(w&0x40000000),bool(w&0x20000000)))
        elif w&0xfffffc1f==0xf240001f: nzcv[:]=[False,(read(rn)&1)==0,False,False] # TST Xn,#1
        elif w&0xffe0fc00==0x8a000000: write(rd,read(rn)&read(rm)) # AND X
        elif w&0xffe0fc00==0xaa000000: write(rd,read(rn)|read(rm)) # ORR X
        elif w&0xffe0fc00==0xca000000: write(rd,read(rn)^read(rm)) # EOR X
        elif w&0xffe0fc00==0x9ac02000: write(rd,read(rn)<<(read(rm)&63)) # LSLV X
        elif w&0xffe0fc00==0x9ac02800: write(rd,signed(read(rn))>>(read(rm)&63)) # ASRV X
        elif w&0xffff0fe0==0x9a9f07e0: write(rd,int(not cond((w>>12)&15))) # CSET alias
        elif w&0xffe0fc00==0x9bc07c00: write(rd,(read(rn)*read(rm))>>64) # UMULH
        elif w&0xffe00c00==0x9a800000: write(rd,read(rn) if cond((w>>12)&15) else read(rm))
        elif w&0xffe0fc00==0x9b407c00: write(rd,(signed(read(rn))*signed(read(rm)))>>64) # SMULH
        elif w&0xffe08000 in (0x9b000000,0x9b008000): # MADD/MSUB
            product=read(rn)*read(rm);write(rd,read(ra)-product if w&0x8000 else read(ra)+product)
        elif w&0xffc0fc00==0x9340fc00: write(rd,signed(read(rn))>>((w>>16)&63)) # ASR immediate (SBFM alias)
        elif w&0xffe0fc00 in (0x9ac00800,0x9ac00c00): # UDIV / SDIV
            l,r=read(rn),read(rm)
            if w&0x400: l,r=signed(l),signed(r);q=(abs(l)//abs(r))*(-1 if (l<0) != (r<0) else 1) if r else 0
            else: q=l//r if r else 0
            write(rd,q)
        elif w in (0xd5033fbf,0xd5033fdf): pass # DMB SY / ISB
        elif w==0xd53be000: write(rd,62500000) # CNTFRQ_EL0
        elif w==0xd53be040: write(rd,_) # monotonic model counter
        elif w==0xd503205f: break # WFE in terminal loop
        else: raise AssertionError(f'unimplemented instruction {w:08x} at {oldpc:016x}')
    else: raise AssertionError('instruction budget exhausted')
    if "VIREL_EXPECT_FIRST_STORE_ALIGNMENT" in os.environ: assert not first_byte_store
    assert wait_reads>=2*len(output), (wait_reads,len(output))
    return bytes(output)

if __name__=='__main__':
    result=trace(sys.argv[1]);expected=(sys.argv[2].replace('\\n','\r\n')+'\r\n').encode()
    assert result==expected,(result,expected)
    print('Instruction trace UART:',repr(result),'; FIFO-full branch exercised. No QEMU execution claimed.')
