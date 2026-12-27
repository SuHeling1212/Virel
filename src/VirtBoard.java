/** QEMU virt 128 MiB memory layout and early console. */
final class VirtBoard {
    static final long LOAD=0x40080000L,UART=0x09000000L;
    static final long DIST=0x08000000L,REDIST=0x080a0000L;
    static final long TABLES=0x45000000L,IMAGE_A=0x40200000L,WORKER=0x40600000L;
    static final long[] PRIVATE_RAM={0x46000000L,0x47000000L,0x41000000L,0x45200000L,0x43200000L};
    static void console(Arm64 a){
        a.imm(0,UART);
        a.writeReg(0x30,0);
        a.writeReg(0x44,0x7ff);
        a.writeReg(0x24,13);
        a.writeReg(0x28,1);
        a.writeReg(0x2c,0x70);
        a.writeReg(0x30,0x301);
    }
}
