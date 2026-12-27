/** QEMU virt GICv3, single EL1 CPU, virtual timer PPI 27. */
final class TimerIRQ {
    static final long DIST=VirtBoard.DIST, REDIST=VirtBoard.REDIST;
    static final long COUNT=0x41000000L-40;
    static final int MASK=1<<27;
    private final RuntimeArm64 a;
    TimerIRQ(RuntimeArm64 a){this.a=a;}
    void map(long table,long nx){
        a.tableEntry(RuntimeArm64.PT_LOW,(int)(DIST>>>21),table|3);
        for(long page:new long[]{DIST,REDIST,REDIST+65536})
            a.tableEntry(table,(int)((page>>>12)&511),page|nx|0x403);
    }
    private void write(int offset,long value){
        a.imm(1,value);a.a.store32(1,0,offset);
    }
    void emit(){
        a.label("irq_init");
        a.imm(0,DIST);write(0,0x12); // ARE_NS and enable group 1 non-secure
        a.imm(0,REDIST);write(0x14,0);
        a.label("irq_wake");
        a.a.load32(1,0,0x14);a.imm(2,4);a.andReg(1,1,2);
        a.zeroCmp(1);a.bc(RuntimeArm64.NE,"irq_wake");
        a.imm(0,REDIST+65536);
        write(0x80,MASK);write(0x418,0x80808080);write(0x100,MASK);
        a.emit(0xd5033f9f);
        a.imm(0,1);a.emit(0xd518cca0);a.emit(0xd5033fdf); // ICC_SRE_EL1
        a.imm(0,255);a.emit(0xd5184600);
        a.imm(0,0);a.emit(0xd518cc80);a.emit(0xd51be320);
        a.imm(0,1);a.emit(0xd518cce0);a.emit(0xd5033fdf);a.emit(0xd65f03c0);

        // Snapshot after masking. A pending timer must wake WFI even with I set.
        if(a.hardware.contains("uart0"))deviceWait();
        a.label("irq_wait");
        a.push(30);a.call("irq_program");
        a.imm(1,COUNT);a.ld(2,1,0);
        a.label("irq_check");
        a.emit(0xd50342df);a.ld(0,1,0);a.cmp(0,2);
        a.bc(RuntimeArm64.NE,"irq_done");
        a.emit(0xd5033f9f);a.emit(0xd503207f); // DSB SY, WFI
        a.emit(0xd50342ff);a.emit(0xd5033fdf);a.branch("irq_check");
        a.label("irq_done");a.emit(0xd50342ff);a.pop(30);a.emit(0xd65f03c0);
        a.label("irq_arm");a.push(30);a.call("irq_program");a.pop(30);
        a.emit(0xd50342ff);a.emit(0xd65f03c0);
        a.label("irq_program");
        a.push(30);a.call("cap_u64");a.pop(30);
        a.zeroCmp(0);a.bc(RuntimeArm64.EQ,"irq_range");
        a.imm(1,0x7fffffff);a.cmp(0,1);a.bc(RuntimeArm64.HI,"irq_range");
        a.emit(0xd50342df);a.emit(0xd51be33f);a.emit(0xd5033fdf);a.emit(0xd51be300); // mask IRQ, write CNTV_TVAL
        a.imm(0,1);a.emit(0xd51be320);a.emit(0xd5033fdf);
        a.emit(0xd65f03c0);
        a.label("irq_range");a.text("Virel trap: timer interval out of range\r\n");a.branch("halt");

        // Save every scratch register used. ELR and SPSR are restored by ERET.
        a.label("irq_entry");a.subi(31,31,32);
        a.st(0,31,0);a.st(1,31,8);a.st(2,31,16);
        a.emit(0xd538cc00);a.imm(1,27);a.cmp(0,1);a.bc(RuntimeArm64.NE,"irq_other");
        a.imm(1,0);a.emit(0xd51be321);a.emit(0xd5033fdf);
        a.imm(1,COUNT);a.ld(2,1,0);a.addi(2,2,1);a.st(2,1,0);
        a.emit(0xd5033f9f);a.emit(0xd518cc20);a.branch("irq_return");
        a.label("irq_other");a.imm(1,1020);a.cmp(0,1);a.bc(RuntimeArm64.LO,"mmu_fault");
        a.label("irq_return");a.ld(0,31,0);a.ld(1,31,8);a.ld(2,31,16);
        a.addi(31,31,32);a.emit(0xd69f03e0);
    }

    // Single-core GICv3. Poll IAR with IRQ masked so no EL1 handler races us.
    // GICD word 1. Register one source only during a bounded wait.
    void spi(String operation){
        boolean wait=operation.equals("IRQ.wait");
        if(wait)a.push(1);
        a.call("cap_u64");a.subi(0,0,32);a.imm(1,31);a.cmp(0,1);a.bc(RuntimeArm64.HI,"trap");
        a.imm(1,1);a.lslv(4,1,0);
        if(!wait){
            a.imm(0,DIST);a.a.store32(4,0,0x204);a.emit(0xd5033f9f);return;
        }
        a.pop(0);a.push(4);a.call("irq_program");a.pop(4);
        a.imm(0,DIST);a.a.store32(4,0,0x84);
        for(int offset=0x420;offset<0x440;offset+=4)write(offset,0x80808080);
        a.a.store32(4,0,0x104);
        String sleep=a.fresh("spi");a.label(sleep);a.emit(0xd5033f9f);a.emit(0xd503207f);
        a.emit(0xd538cc02);a.imm(1,1020);a.cmp(2,1);a.bc(RuntimeArm64.HS,sleep);
        a.emit(0xd51be33f);a.emit(0xd5033fdf);
        a.a.store32(4,0,0x184);a.emit(0xd5033f9f);a.emit(0xd518cc22);a.emit(0xd5033fdf);
        a.mov(0,2);a.call("num_encode");
    }
    void deviceWait(){
        a.label("device_wait");a.push(30);a.call("irq_program");
        a.imm(0,DIST);write(0x84,2);write(0x420,0x80808080);write(0x104,2);
        a.imm(0,Arm64.UART);write(0x38,0x50); // PL011 RX and receive timeout
        a.label("device_sleep");a.emit(0xd5033f9f);a.emit(0xd503207f);
        a.emit(0xd538cc02);a.imm(1,1020);a.cmp(2,1);a.bc(RuntimeArm64.HS,"device_sleep");
        a.emit(0xd51be33f);a.emit(0xd5033fdf);
        a.imm(0,Arm64.UART);write(0x38,0);
        a.imm(0,DIST);write(0x184,2);write(0x284,2);
        a.emit(0xd5033f9f);a.emit(0xd518cc22);a.emit(0xd5033fdf);
        a.mov(0,2);a.pop(30);a.emit(0xd65f03c0);
    }
}
