import java.util.*;

final class LibObjects {
    static void exceptionRuntime(RuntimeArm64 rt) {
        // [previous handler, catch PC, frame pointer, x19..x27]. x28 is the live heap cursor.
        rt.label("install_handler");
        rt.subi(31, 31, 96);
        rt.checkStack();
        rt.imm(9, rt.HANDLER);
        rt.ld(10, 9, 0);
        rt.st(10, 31, 0);
        rt.addi(10, 30, 4);
        rt.st(10, 31, 8);
        rt.st(29, 31, 16);
        for (int r = 19; r <= 27; r++) rt.st(r, 31, 24 + (r - 19) * 8);
        rt.mov(10, 31);
        rt.st(10, 9, 0);
        rt.ret();
        rt.label("raise_string");
        rt.imm(9, rt.HANDLER);
        rt.ld(10, 9, 0);
        rt.zeroCmp(10);
        rt.bc(RuntimeArm64.EQ, "uncaught");
        rt.mov(31, 10);
        rt.ld(11, 31, 0);
        rt.st(11, 9, 0);
        rt.ld(30, 31, 8);
        rt.ld(29, 31, 16);
        for (int r = 19; r <= 27; r++) rt.ld(r, 31, 24 + (r - 19) * 8);
        rt.addi(31, 31, 96);
        rt.ret();
        rt.label("uncaught");
        rt.push(0);
        rt.text("Virel uncaught: ");
        rt.pop(0);
        rt.call("printstring");
        rt.text("\r\n");
        rt.branch("halt");
    }
    static void objectRuntime(RuntimeArm64 rt) {
        rt.label("print_null");
        rt.push(30);
        rt.text("null");
        rt.pop(30);
        rt.ret();
        // Bounded, side-effect-free representation. Method bodies are never invoked.
        for (RuntimeArm64.Klass k : rt.classes.values()) {
            rt.label(k.printLabel);
            rt.zeroCmp(0);
            rt.bc(RuntimeArm64.EQ, "print_null");
            rt.ld(16, 0, 8);
            for (RuntimeArm64.Klass c : rt.descendants(k)) {
                rt.imm(17, c.id);
                rt.cmp(16, 17);
                rt.bc(RuntimeArm64.EQ, c.printBody);
            }
            rt.branch("object_trap");
        }
        for (RuntimeArm64.Klass k : rt.classes.values()) {
            String depth = rt.fresh("object_depth"), done = rt.fresh("object_print_done"),
                   scan = rt.fresh("object_scan"), cycle = rt.fresh("object_cycle"),
                   body = rt.fresh("object_body");
            rt.label(k.printBody);
            rt.alive(0);
            rt.push(30);
            rt.push(19);
            rt.push(20);
            rt.push(21);
            rt.mov(19, 0);
            rt.mov(20, 1);
            rt.mov(21, 2);
            rt.mov(3, 21);
            rt.label(scan);
            rt.zeroCmp(3);
            rt.bc(RuntimeArm64.EQ, body);
            rt.ld(4, 3, 8);
            rt.cmp(4, 19);
            rt.bc(RuntimeArm64.EQ, cycle);
            rt.ld(3, 3, 0);
            rt.branch(scan);
            rt.label(body);
            rt.zeroCmp(20);
            rt.bc(RuntimeArm64.EQ, depth);
            rt.subi(31, 31, 16);
            rt.checkStack();
            rt.st(21, 31, 0);
            rt.st(19, 31, 8);
            rt.mov(21, 31);
            rt.text(k.name + " {");
            boolean first = true;
            for (RuntimeArm64.Field f : k.fields.values())
                if (f.exported()) {
                    if (!first)
                        rt.text(",");
                    rt.text(" " + f.name() + ": ");
                    rt.ld(0, 19, f.offset());
                    if (f.type() == RuntimeArm64.Ty.STRING)
                        rt.call("print_quoted");
                    else if (f.type().element != null || f.type().mapValue != null) {
                        rt.subi(1, 20, 1);
                        rt.mov(2, 21);
                        rt.call(rt.arrayPrintLabel(f.type()));
                    } else if (f.type().klass != null) {
                        rt.subi(1, 20, 1);
                        rt.mov(2, 21);
                        rt.call(f.type().klass.printLabel);
                    } else
                        rt.printValue(f.type(), k.node);
                    first = false;
                }
            Set<String> names = new LinkedHashSet<>();
            for (RuntimeArm64.Method m : k.methods.values())
                if (m.exported() && !m.name().equals("init"))
                    names.add(m.name());
            for (String name : names) {
                if (!first)
                    rt.text(",");
                rt.text(" func " + name);
                first = false;
            }
            rt.text(" }");
            rt.addi(31, 31, 16);
            rt.branch(done);
            rt.label(depth);
            rt.text("<max depth>");
            rt.branch(done);
            rt.label(cycle);
            rt.text("<cycle>");
            rt.label(done);
            rt.pop(21);
            rt.pop(20);
            rt.pop(19);
            rt.pop(30);
            rt.ret();
        }
        rt.label("print_object_array");
        rt.push(30);
        rt.push(0);
        rt.push(19);
        rt.push(20);
        rt.push(21);
        rt.mov(19, 0);
        rt.ld(20, 19, 0);
        rt.addi(19, 19, 8);
        rt.imm(21, 256);
        rt.text("[");
        rt.label("object_array_loop");
        rt.zeroCmp(20);
        rt.bc(RuntimeArm64.EQ, "object_array_done");
        rt.zeroCmp(21);
        rt.bc(RuntimeArm64.EQ, "object_array_limit");
        rt.ld(0, 19, 0);
        rt.call("printnum");
        rt.addi(19, 19, 8);
        rt.subi(20, 20, 1);
        rt.subi(21, 21, 1);
        rt.zeroCmp(20);
        rt.bc(RuntimeArm64.EQ, "object_array_done");
        rt.text(", ");
        rt.branch("object_array_loop");
        rt.label("object_array_limit");
        rt.text("...");
        rt.label("object_array_done");
        rt.text("]");
        rt.pop(21);
        rt.pop(20);
        rt.pop(19);
        rt.pop(0);
        rt.pop(30);
        rt.ret();
        rt.label("print_quoted");
        rt.push(30);
        rt.push(19);
        rt.push(20);
        rt.push(21);
        rt.push(22);
        rt.mov(19, 0);
        rt.ld(20, 19, 0);
        rt.addi(19, 19, 8);
        rt.imm(22, 256);
        rt.text("\"");
        rt.label("quoted_loop");
        rt.zeroCmp(20);
        rt.bc(RuntimeArm64.EQ, "quoted_done");
        rt.zeroCmp(22);
        rt.bc(RuntimeArm64.EQ, "quoted_limit");
        rt.ld(21, 19, 0);
        rt.addi(19, 19, 8);
        rt.subi(20, 20, 1);
        rt.subi(22, 22, 1);
        rt.imm(0, '\"');
        rt.cmp(21, 0);
        rt.bc(RuntimeArm64.EQ, "quoted_escape");
        rt.imm(0, '\\');
        rt.cmp(21, 0);
        rt.bc(RuntimeArm64.EQ, "quoted_escape");
        rt.imm(0, 32);
        rt.cmp(21, 0);
        rt.bc(RuntimeArm64.LO, "quoted_control");
        rt.mov(0, 21);
        rt.call("putcp");
        rt.branch("quoted_loop");
        rt.label("quoted_escape");
        rt.text("\\");
        rt.mov(0, 21);
        rt.call("putcp");
        rt.branch("quoted_loop");
        rt.label("quoted_control");
        rt.text("\\u00");
        rt.imm(1, 16);
        rt.udiv(2, 21, 1);
        rt.addi(0, 2, '0');
        rt.call("putc");
        rt.imm(1, 16);
        rt.udiv(2, 21, 1);
        rt.msub(0, 2, 1, 21);
        rt.imm(1, 10);
        rt.cmp(0, 1);
        rt.bc(RuntimeArm64.LO, "quoted_hex_digit");
        rt.addi(0, 0, 'a' - 10);
        rt.branch("quoted_hex_out");
        rt.label("quoted_hex_digit");
        rt.addi(0, 0, '0');
        rt.label("quoted_hex_out");
        rt.call("putc");
        rt.branch("quoted_loop");
        rt.label("quoted_limit");
        rt.text("...");
        rt.label("quoted_done");
        rt.text("\"");
        rt.pop(22);
        rt.pop(21);
        rt.pop(20);
        rt.pop(19);
        rt.pop(30);
        rt.ret();
        rt.label("null_trap");
        rt.text("Virel trap: null object reference\r\n");
        rt.branch("halt");
        rt.label("object_trap");
        rt.text("Virel trap: destroyed object reference\r\n");
        rt.branch("halt");
    }
}
