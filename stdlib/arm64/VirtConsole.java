/** QEMU virt transport. EL0 uses the task monitor for writes and exit.
 * There is no EL0 receive service. Direct reads fault under the MMU. */
final class VirtConsole {
    static void receive(RuntimeArm64 rt) {
        // PL011 receive FIFO polling, with hardware framing/parity/overrun/break errors rejected.
        rt.label("getc");
        rt.imm(9, Arm64.UART);
        rt.label("getc_wait");
        rt.a.load32(10, 9, 0x18);
        rt.pollSet(10, 4);
        rt.a.load32(0, 9, 0);
        rt.imm(3, 0xf00);
        rt.andReg(4, 0, 3);
        rt.zeroCmp(4);
        rt.bc(RuntimeArm64.NE, "uart_rx_trap");
        rt.imm(3, 255);
        rt.andReg(0, 0, 3);
        rt.ret();
        rt.label("uart_rx_trap");
        rt.text("Virel trap: UART receive error\r\n");
        rt.branch("halt");
        rt.label("uart_readable");
        rt.alive(0);
        rt.imm(9, Arm64.UART);
        rt.dmbSystem();
        rt.a.load32(0, 9, 24);
        rt.dmbSystem();
        rt.imm(3, 16);
        rt.andReg(0, 0, 3);
        rt.zeroCmp(0);
        rt.cset(0, RuntimeArm64.EQ);
        rt.ret();
        rt.label("uart_receive");
        rt.alive(0);
        rt.push(30);
        rt.imm(3, rt.LINE_CR_PENDING);
        rt.st(31, 3, 0);
        rt.dmbSystem();
        rt.call("getc");
        rt.dmbSystem();
        rt.call("num_encode");
        rt.pop(30);
        rt.ret();

    }
    static void transmit(RuntimeArm64 rt) {
        rt.label("putc");
        if (rt.user) {
            rt.svc(1);
            rt.ret();
        }
        rt.imm(9, Arm64.UART);
        rt.a.load32(10, 9, 0x18);
        rt.pollSet(10, 5);
        rt.a.store32(0, 9, 0);
        rt.ret();
    }
    static void halt(RuntimeArm64 rt) {
        rt.label("halt");
        if (rt.user)
            rt.svc(0);
        rt.wfe();
        rt.branch("halt");
    }
}
