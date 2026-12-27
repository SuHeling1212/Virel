import java.nio.file.Path;
import java.util.*;

/** Two statically linked EL0 images. Only the active task has a TTBR0 mapping. */
final class UserContext {
    static final long ROOT=RuntimeArm64.PT_ROOT, VALUE=ROOT+0x12000;
    static final int BLOCK=1<<21;
    final byte[][] code=new byte[2][];
    UserContext(Path first,Path second,int opt,long budget)throws Exception{
        for(int i=0;i<2;i++){
            Path path=i==0?first:second;
            if(path==null)continue;
            code[i]=new RuntimeArm64(BLOCK,Set.of(),opt,budget,true).image(new Modules(path).link(path));
            if(code[i].length>BLOCK)throw new Diagnostic(1,1,"task exceeds 2 MiB");
        }
    }
    byte[] pack(byte[] kernel){
        int start=(int)(0x40200000L-Arm64.LOAD);
        if(kernel.length>start)throw new Diagnostic(1,1,"kernel overlaps task code");
        byte[] out=Arrays.copyOf(kernel,start+BLOCK*(code[1]==null?1:2));
        for(int i=0;i<2;i++)if(code[i]!=null)System.arraycopy(code[i],0,out,start+i*BLOCK,code[i].length);
        return out;
    }
    long table(int i){return ROOT+0x8000+i*4096;}
    long context(int i){return ROOT+0x10000+i*4096;}
    void map(RuntimeArm64 a,long nx){
        for(int i=0;i<2;i++)if(code[i]!=null){
            a.tableEntry(table(i),9,(ROOT+0x6000+i*4096)|3);
            a.tableEntry(table(i),0,(0x40200000L+i*BLOCK)|0x7c5L|(1L<<53));
            // Map only the upper MiB of the stack block. Leave a hardware guard below.
            long stack=ROOT+0xa000+i*4096;
            a.tableEntry(table(i),2,stack|3);
            a.imm(9,stack+2048);a.imm(10,(0x46100000L+i*0x1000000L)|nx|0x747);
            a.imm(11,stack+4096);a.imm(12,4096);
            a.label("task_stack"+i);
            a.st(10,9,0);a.addi(9,9,8);a.add(10,10,12);a.cmp(9,11);
            a.bc(RuntimeArm64.LO,"task_stack"+i);
            for(int j=3;j<=8;j++)
                a.tableEntry(table(i),j,(0x46000000L+i*0x1000000L+(j-2)*BLOCK)|nx|0x745);
            a.tableEntry(context(i),32,0x80000000L);
            a.tableEntry(context(i),33,0x340);
            a.tableEntry(context(i),31,0x805fffd0L);
        }
    }
    static final long PAGE=ROOT+0x13000;
    // The lower address space is detached while EL1 changes grants.
    void bind(RuntimeArm64 a,String name){
        long l3=ROOT+(name.endsWith("A")?0x6000:0x7000);
        a.tableEntry(l3,0,name.startsWith("CPU.map")?PAGE|0x747L|(3L<<53):0);
        invalidate(a);
    }
    static void shared(RuntimeArm64 a,String name){
        if(name.equals("Shared.fence")){a.emit(0xd5033bbf);return;}
        boolean load=name.equals("Shared.load");
        if(!load)a.push(1);
        a.call("cap_u64");a.imm(1,512);a.cmp(0,1);a.bc(RuntimeArm64.HS,"trap");
        a.imm(1,3);a.lslv(0,0,1);a.imm(1,a.user?0x81200000L:PAGE);a.add(2,1,0);
        if(load)a.emit(0xc8dffc40); // LDAR x0,[x2]
        else{
            a.pop(0);a.push(2);a.call("cap_u64");a.pop(2);
            if(name.equals("Shared.store")){a.emit(0xc89ffc40);return;}
            String retry=a.fresh("exclusive");a.label(retry);
            a.emit(0xc85ffc41);a.add(3,1,0);a.emit(0xc804fc43); // LDAXR / STLXR
            a.zeroCmp(4);a.bc(RuntimeArm64.NE,retry);a.mov(0,1);
        }
        a.call("cap_uencode");
    }
    void invalidate(RuntimeArm64 a){
        a.emit(0xd5033f9f);a.emit(0xd508871f);a.emit(0xd5033f9f);a.emit(0xd5033fdf);
    }
    void save(RuntimeArm64 a){
        a.st(30,31,104);a.ld(30,31,96);
        for(int r=0;r<30;r++)a.st(r,30,r*8);
        a.ld(0,31,104);a.st(0,30,240);
        a.emit(0xd5384100);a.st(0,30,248);
        a.emit(0xd5384020);a.st(0,30,256);
        a.emit(0xd5384000);a.st(0,30,264);
    }
    void emit(RuntimeArm64 a){
        for(int i=0;i<2;i++)if(code[i]!=null){
            a.label("enter"+i);a.push(30);a.call("cap_u64");a.pop(30);
            a.zeroCmp(0);a.bc(RuntimeArm64.EQ,"irq_range");
            a.imm(1,0x7fffffff);a.cmp(0,1);a.bc(RuntimeArm64.HI,"irq_range");
            a.emit(0xd50342df);a.emit(0xd51be33f);a.emit(0xd5033fdf);
            a.subi(31,31,112);a.checkStack();
            for(int r=19;r<=30;r++)a.st(r,31,(r-19)*8);
            a.imm(30,context(i));a.st(30,31,96);
            a.ld(1,30,288);a.zeroCmp(1);a.bc(RuntimeArm64.NE,"finished");
            a.tableEntry(ROOT,2,table(i)|3);invalidate(a);
            a.ld(1,30,248);a.emit(0xd5184101);
            a.ld(1,30,256);a.emit(0xd5184021);
            a.ld(1,30,264);a.emit(0xd5184001);
            a.emit(0xd51be300);a.imm(1,1);a.emit(0xd51be321);a.emit(0xd5033fdf);
            for(int r=0;r<=30;r++)a.ld(r,30,r*8);
            a.emit(0xd69f03e0);
        }
        a.label("lower_irq");save(a);
        a.emit(0xd538cc00);a.emit(0xd51be33f);a.emit(0xd5033fdf);a.imm(1,27);a.cmp(0,1);a.bc(RuntimeArm64.NE,"mmu_fault");
        a.emit(0xd5033f9f);a.emit(0xd518cc20);
        a.imm(0,1);a.imm(1,0);a.branch("report");
        a.label("lower_sync");save(a);a.emit(0xd51be33f);a.emit(0xd5033fdf);
        a.emit(0xd5385200);a.imm(2,1<<26);a.udiv(1,0,2);
        a.imm(2,21);a.cmp(1,2);a.bc(RuntimeArm64.NE,"task_fault");
        a.imm(2,65535);a.andReg(0,0,2);a.imm(1,0);
        a.zeroCmp(0);a.bc(RuntimeArm64.EQ,"terminal");
        a.imm(2,2);a.cmp(0,2);a.bc(RuntimeArm64.EQ,"report");
        a.imm(0,4);a.ld(1,30,0);a.imm(2,255);a.andReg(1,1,2);a.branch("report");
        a.label("task_fault");a.imm(0,3);
        a.label("terminal");a.imm(2,1);a.st(2,30,288);a.st(0,30,272);a.st(1,30,280);
        a.label("finished");a.ld(0,30,272);a.ld(1,30,280);
        a.label("report");a.imm(2,VALUE);a.st(1,2,0);
        a.tableEntry(ROOT,2,0);invalidate(a);
        for(int r=19;r<=30;r++)a.ld(r,31,(r-19)*8);
        a.addi(31,31,112);a.emit(0xd518403e);a.imm(1,0x3c5);a.emit(0xd5184001);
        a.emit(0xd69f03e0);
    }
}
