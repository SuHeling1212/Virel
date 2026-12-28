/** Fast contiguous scan for the source-level array search operations. */
final class LibArraySearch {
    static void emit(RuntimeArm64 rt) {
        for (var ent : rt.arrayFindLabels.entrySet()) {
            RuntimeArm64.Ty e = ent.getKey();
            String loop = rt.fresh("find_loop"), yes = rt.fresh("find_yes"), no = rt.fresh("find_no"),
                   done = rt.fresh("find_done");
            rt.label(ent.getValue());
            rt.saveBig();
            rt.mov(19, 0);
            rt.mov(20, 1);
            rt.imm(21, 0);
            rt.ld(22, 19, 0);
            rt.label(loop);
            rt.cmp(21, 22);
            rt.bc(RuntimeArm64.HS, no);
            rt.imm(3, 8);
            rt.madd(4, 21, 3, 19);
            rt.ld(0, 4, 8);
            rt.mov(1, 20);
            if (e == RuntimeArm64.Ty.INT)
                rt.call("num_equal");
            else if (e == RuntimeArm64.Ty.STRING || rt.childType(e) != null)
                rt.call(rt.equalLabel(e));
            else {
                rt.cmp(0, 1);
                rt.cset(0, RuntimeArm64.EQ);
            }
            rt.zeroCmp(0);
            rt.bc(RuntimeArm64.NE, yes);
            rt.addi(21, 21, 1);
            rt.branch(loop);
            rt.label(yes);
            rt.mov(0, 21);
            rt.call("num_encode");
            rt.branch(done);
            rt.label(no);
            rt.imm(0, -1);
            rt.label(done);
            rt.restoreBig();
        }
    }
}
