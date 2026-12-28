import java.util.*;

final class LibStrings {
    static void scalarByte(RuntimeArm64 rt, int shift, int prefix, boolean continuation) {
        rt.imm(2, 1L << shift);
        rt.udiv(3, 11, 2);
        if (continuation) {
            rt.imm(2, 64);
            rt.udiv(4, 3, 2);
            rt.msub(3, 4, 2, 3);
        }
        rt.addi(0, 3, prefix);
        rt.call("putc");
    }
    static void stringRuntime(RuntimeArm64 rt) {
        rt.label("string_from_cp");
        rt.imm(3, 0x10ffff);
        rt.cmp(0, 3);
        rt.bc(RuntimeArm64.HI, "unicode_trap");
        rt.imm(3, 0xd800);
        rt.cmp(0, 3);
        rt.bc(RuntimeArm64.LO, "scalar_valid");
        rt.imm(3, 0xdfff);
        rt.cmp(0, 3);
        rt.bc(RuntimeArm64.HI, "scalar_valid");
        rt.branch("unicode_trap");
        rt.label("scalar_valid");
        rt.mov(1, 0);
        rt.imm(0, 1);
        rt.mov(11, 30);
        rt.call("alloc_leaf_full");
        rt.st(1, 0, 8);
        rt.mov(30, 11);
        rt.ret();

        // Concatenate the left x1 and right x0 immutable scalar sequences.
        // Keep separate allocation layouts but share the copy loop.
        for(boolean text:new boolean[]{false,true}){
            rt.label(text?"string_concat":"array_concat");
            rt.mov(10, 1);
            rt.mov(12, 0);
            rt.mov(11, 30);
            rt.ld(13, 10, 0);
            rt.ld(14, 12, 0);
            rt.add(0, 13, 14);
            rt.call(text?"alloc_leaf_full":"alloc_overwrite");
            if(!text)rt.branch("concat_copy");
        }
        rt.label("concat_copy");
        rt.addi(3, 0, 8);
        rt.addi(10, 10, 8);
        rt.addi(12, 12, 8);
        rt.imm(6, 4);
        rt.label("concat_bulk");
        rt.cmp(13, 6);
        rt.bc(RuntimeArm64.LO, "concat_left");
        for (int k = 0; k < 32; k += 8) {
            rt.ld(4, 10, k);
            rt.st(4, 3, k);
        }
        rt.addi(10, 10, 32);
        rt.addi(3, 3, 32);
        rt.subi(13, 13, 4);
        rt.branch("concat_bulk");
        rt.label("concat_left");
        rt.zeroCmp(13);
        rt.bc(RuntimeArm64.EQ, "concat_right");
        rt.ld(4, 10, 0);
        rt.st(4, 3, 0);
        rt.addi(10, 10, 8);
        rt.addi(3, 3, 8);
        rt.subi(13, 13, 1);
        rt.branch("concat_left");
        rt.label("concat_right");
        rt.zeroCmp(14);
        rt.bc(RuntimeArm64.EQ, "concat_done");
        rt.ld(4, 12, 0);
        rt.st(4, 3, 0);
        rt.addi(12, 12, 8);
        rt.addi(3, 3, 8);
        rt.subi(14, 14, 1);
        rt.branch("concat_right");
        rt.label("concat_done");
        rt.mov(30, 11);
        rt.ret();

        // x0 source, x1 start, x2 exclusive end. Unsigned comparisons also reject negatives.
        // Keep separate allocation layouts but share the copy loop.
        for(boolean text:new boolean[]{false,true}){
            rt.label(text?"string_slice":"array_slice");
            rt.ld(3, 0, 0);
            rt.cmp(2, 3);
            rt.bc(RuntimeArm64.HI, "memory_trap");
            rt.cmp(1, 2);
            rt.bc(RuntimeArm64.HI, "memory_trap");
            // Preserve the exact source allocation root across collection.
            rt.push(0);
            rt.imm(3, 8);
            rt.madd(10, 1, 3, 0);
            rt.addi(10, 10, 8);
            rt.sub(12, 2, 1);
            rt.mov(11, 30);
            rt.mov(0, 12);
            rt.call(text?"alloc_leaf_full":"alloc_overwrite");
            if(!text)rt.branch("slice_copy");
        }
        rt.label("slice_copy");
        rt.pop(14);
        rt.addi(3, 0, 8);
        rt.label("slice_loop");
        rt.zeroCmp(12);
        rt.bc(RuntimeArm64.EQ, "slice_done");
        rt.ld(4, 10, 0);
        rt.st(4, 3, 0);
        rt.addi(10, 10, 8);
        rt.addi(3, 3, 8);
        rt.subi(12, 12, 1);
        rt.branch("slice_loop");
        rt.label("slice_done");
        rt.mov(30, 11);
        rt.ret();

        // Search scalar sequences, including empty needle, with bounded comparisons.
        rt.label("string_index_of");
        rt.ld(2, 0, 0);
        rt.ld(3, 1, 0);
        rt.cmp(3, 2);
        rt.bc(RuntimeArm64.HI, "str_notfound");
        rt.sub(4, 2, 3);
        rt.imm(5, 0);
        rt.addi(0, 0, 8);
        rt.addi(1, 1, 8);
        rt.imm(2, 8);
        rt.label("str_search_outer");
        rt.cmp(5, 4);
        rt.bc(RuntimeArm64.HI, "str_notfound");
        rt.madd(6, 5, 2, 0);
        rt.mov(7, 1);
        rt.mov(8, 3);
        rt.label("str_search_inner");
        rt.zeroCmp(8);
        rt.bc(RuntimeArm64.EQ, "str_found");
        rt.ld(9, 6, 0);
        rt.ld(10, 7, 0);
        rt.cmp(9, 10);
        rt.bc(RuntimeArm64.NE, "str_search_next");
        rt.addi(6, 6, 8);
        rt.addi(7, 7, 8);
        rt.subi(8, 8, 1);
        rt.branch("str_search_inner");
        rt.label("str_search_next");
        rt.addi(5, 5, 1);
        rt.branch("str_search_outer");
        rt.label("str_found");
        rt.mov(0, 5);
        rt.ret();
        rt.label("str_notfound");
        rt.imm(0, -1);
        rt.ret();

        // Decimal conversion via unsigned magnitude, including signed i64 minimum.
        rt.label("int_to_string");
        rt.imm(1, 1);
        rt.andReg(2, 0, 1);
        rt.zeroCmp(2);
        rt.bc(RuntimeArm64.EQ, "num_string_box");
        rt.asr1(0, 0);
        rt.branch("raw_to_string");
        rt.label("num_string_box");
        rt.ld(2, 0, 0);
        rt.zeroCmp(2);
        rt.bc(RuntimeArm64.EQ, "rat_to_string");
        rt.branch("big_to_string");
        rt.label("raw_to_string");
        rt.mov(10, 0);
        rt.mov(11, 30);
        rt.imm(12, 0);
        rt.zeroCmp(10);
        rt.bc(RuntimeArm64.GE, "intstr_magnitude");
        rt.sub(10, 31, 10);
        rt.imm(12, 1);
        rt.label("intstr_magnitude");
        rt.imm(13, 1);
        rt.mov(14, 10);
        rt.imm(6, 10);
        rt.label("intstr_count");
        rt.udiv(14, 14, 6);
        rt.zeroCmp(14);
        rt.bc(RuntimeArm64.EQ, "intstr_alloc");
        rt.addi(13, 13, 1);
        rt.branch("intstr_count");
        rt.label("intstr_alloc");
        rt.add(0, 13, 12);
        rt.call("alloc_leaf");
        rt.ld(14, 0, 0);
        rt.imm(3, 8);
        rt.madd(14, 14, 3, 0);
        rt.imm(6, 10);
        rt.label("intstr_fill");
        rt.udiv(7, 10, 6);
        rt.msub(8, 7, 6, 10);
        rt.addi(8, 8, '0');
        rt.st(8, 14, 0);
        rt.mov(10, 7);
        rt.subi(14, 14, 8);
        rt.subi(13, 13, 1);
        rt.zeroCmp(13);
        rt.bc(RuntimeArm64.NE, "intstr_fill");
        rt.zeroCmp(12);
        rt.bc(RuntimeArm64.EQ, "intstr_done");
        rt.imm(8, '-');
        rt.st(8, 0, 8);
        rt.label("intstr_done");
        rt.mov(30, 11);
        rt.ret();

        rt.label("putcp");
        rt.imm(2, 0x80);
        rt.cmp(0, 2);
        rt.bc(RuntimeArm64.HS, "utf_multibyte");
        rt.branch("putc");
        rt.label("utf_multibyte");
        rt.mov(11, 0);
        rt.mov(14, 30);
        rt.imm(2, 0x800);
        rt.cmp(11, 2);
        rt.bc(RuntimeArm64.HS, "utf_three_or_four");
        rt.scalarByte(6, 0xc0, false);
        rt.branch("utf_last");
        rt.label("utf_three_or_four");
        rt.imm(2, 0x10000);
        rt.cmp(11, 2);
        rt.bc(RuntimeArm64.HS, "utf_four");
        rt.scalarByte(12, 0xe0, false);
        rt.branch("utf_penultimate");
        rt.label("utf_four");
        rt.scalarByte(18, 0xf0, false);
        rt.scalarByte(12, 0x80, true);
        rt.label("utf_penultimate");
        rt.scalarByte(6, 0x80, true);
        rt.label("utf_last");
        rt.scalarByte(0, 0x80, true);
        rt.mov(30, 14);
        rt.ret();
        rt.label("printstring");
        rt.push(30);
        rt.push(19);
        rt.push(20);
        rt.mov(19, 0);
        rt.ld(20, 19, 0);
        rt.addi(19, 19, 8);
        rt.label("printstring_loop");
        rt.zeroCmp(20);
        rt.bc(RuntimeArm64.EQ, "printstring_done");
        rt.ld(0, 19, 0);
        rt.call("putcp");
        rt.addi(19, 19, 8);
        rt.subi(20, 20, 1);
        rt.branch("printstring_loop");
        rt.label("printstring_done");
        rt.pop(20);
        rt.pop(19);
        rt.pop(30);
        rt.ret();
        rt.label("unicode_trap");
        rt.text("Virel trap: invalid Unicode scalar\r\n");
        rt.branch("halt");
    }
    // Tagged compact integer or hidden [sign, count, base-2^32 limbs].
    // All boxed values published to source are normalized and immutable.
    // Both arguments remain intact for the boxed/rational fallback.
}
