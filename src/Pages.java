/** EL1 only, with all user tables detached. Frames have opaque generation IDs. */
final class Pages {
    static final long IDS=UserContext.ROOT+0x40000, BASE=UserContext.ROOT+0x100000;
    static int arity(String name){
        return switch(name){case "Pages.allocate"->0;case "Pages.free"->1;case "Pages.unmap"->2;default->3;};
    }
    static void emit(RuntimeArm64 a,String name){
        String end=a.fresh("page_end"),fail=a.fresh("page_fail");
        boolean alloc=name.equals("Pages.allocate"),free=name.equals("Pages.free");
        if(!alloc&&!free){
            // x0 task, x1 virtual page 1..256, x2 frame ID when mapping.
            String ready=a.fresh("table_ready");
            a.zeroCmp(0);a.bc(RuntimeArm64.EQ,fail);
            for(int i=2;i<UserContext.RAM.length;i++){
                a.imm(3,a.tasks.context(i));a.ld(4,3,296);a.imm(5,a.tasks.grant(i));
                a.cmp(0,4);a.bc(RuntimeArm64.EQ,ready);
            }
            a.branch(fail);a.label(ready);
            a.imm(3,3);a.cmp(1,3);a.bc(RuntimeArm64.LO,fail);
            a.imm(3,513);a.cmp(1,3);a.bc(RuntimeArm64.HI,fail);
            a.subi(1,1,1);a.imm(3,2);a.lslv(1,1,3);a.add(5,5,1);
            if(name.equals("Pages.unmap")){
                a.ld(4,5,0);a.zeroCmp(4);a.bc(RuntimeArm64.EQ,fail);
                a.st(31,5,0);a.imm(0,1);a.branch(end);
            }
            a.mov(0,2);
        }
        if(alloc)a.imm(0,0);
        else{a.zeroCmp(0);a.bc(RuntimeArm64.EQ,fail);}
        a.imm(6,IDS);a.imm(7,BASE);a.imm(8,IDS+2048);a.imm(12,4096);
        String scan=a.fresh("find_page"),found=a.fresh("frame");
        a.label(scan);a.ld(4,6,0);a.cmp(0,4);a.bc(RuntimeArm64.EQ,found);
        a.addi(6,6,8);a.add(7,7,12);a.cmp(6,8);a.bc(RuntimeArm64.LO,scan);a.branch(fail);
        a.label(found);
        if(alloc){
            a.add(4,7,12);String scrub=a.fresh("zero_page");
            a.label(scrub);a.st(31,7,0);a.addi(7,7,8);a.cmp(7,4);a.bc(RuntimeArm64.LO,scrub);
            a.ld(0,8,0);a.addi(0,0,2);a.zeroCmp(0);a.bc(RuntimeArm64.MI,"trap");
            a.st(0,8,0);a.addi(0,0,1);a.st(0,6,0);
        }else{
            a.imm(3,0x747L|(3L<<53));a.add(7,7,3);
            if(free){
                for(int i=2;i<UserContext.RAM.length;i++){
                    long table=a.tasks.grant(i);
                    a.imm(3,table+8);a.imm(4,table+2056);
                    String loop=a.fresh("revoke"),next=a.fresh("skip");
                    a.label(loop);a.ld(5,3,0);a.cmp(5,7);a.bc(RuntimeArm64.NE,next);
                    a.st(31,3,0);a.label(next);a.addi(3,3,8);a.cmp(3,4);a.bc(RuntimeArm64.LO,loop);
                }
                a.st(31,6,0);
            }else{
                a.ld(4,5,0);a.zeroCmp(4);a.bc(RuntimeArm64.NE,fail);a.st(7,5,0);
            }
            a.imm(0,1);
        }
        a.branch(end);a.label(fail);a.imm(0,alloc?1:0);a.label(end);
        a.tasks.invalidate(a);
    }
}
