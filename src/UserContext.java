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
    byte[] secondary;
    int slots(){return secondary==null?RAM.length:RAM.length-1;}
    void worker(Path path,int opt,long budget)throws Exception{
        secondary=new RuntimeArm64(BLOCK,Set.of(),opt,budget,false,true).image(new Modules(path).link(path));
        if(secondary.length>BLOCK)throw new Diagnostic(1,1,"worker exceeds 2 MiB");
    }
    byte[] pack(byte[] kernel){
        int start=(int)(VirtBoard.IMAGE_A-Arm64.LOAD);
        if(kernel.length>start)throw new Diagnostic(1,1,"kernel overlaps task code");
        byte[] out=Arrays.copyOf(kernel,start+BLOCK*(secondary!=null?3:code[1]==null?1:2));
        for(int i=0;i<2;i++)if(code[i]!=null)System.arraycopy(code[i],0,out,start+i*BLOCK,code[i].length);
        if(secondary!=null)System.arraycopy(secondary,0,out,start+2*BLOCK,secondary.length);
        return out;
    }
    static final long[] RAM=VirtBoard.PRIVATE_RAM;
    long table(int i){return ROOT+0x20000+i*16384;}
    long grant(int i){return table(i)+4096;}
    long context(int i){return table(i)+8192;}
    void map(RuntimeArm64 a,long nx){
        for(int i=0;i<RAM.length;i++)if(i>=2||code[i]!=null){
            if(i>=2)for(int b=0;b<7;b++)
                a.tableEntry(RuntimeArm64.PT_RAM,(int)((RAM[i]-0x40000000L)/BLOCK)+b,(RAM[i]+b*BLOCK)|nx|0x705);
            a.tableEntry(table(i),9,grant(i)|3);
            a.tableEntry(table(i),0,(VirtBoard.IMAGE_A+(i>=2?0:i)*BLOCK)|0x7c5L|(1L<<53));
            // Map only the upper MiB of the stack block. Leave a hardware guard below.
            long stack=table(i)+12288;
            a.tableEntry(table(i),2,stack|3);
            a.imm(9,stack+2048);a.imm(10,(RAM[i]+0x100000)|nx|0x747);
            a.imm(11,stack+4096);a.imm(12,4096);
            a.label("task_stack"+i);
            a.st(10,9,0);a.addi(9,9,8);a.add(10,10,12);a.cmp(9,11);
            a.bc(RuntimeArm64.LO,"task_stack"+i);
            for(int j=3;j<=8;j++)
                a.tableEntry(table(i),j,(RAM[i]+(j-2)*BLOCK)|nx|0x745);
            a.tableEntry(context(i),32,0x80000000L);
            a.tableEntry(context(i),33,0x340);
            a.tableEntry(context(i),31,0x805fffd0L);
        }
    }
    static final long PAGE=ROOT+0x13000;
    // The lower address space is detached while EL1 changes grants.
    void bind(RuntimeArm64 a,String name){
        long l3=grant(name.endsWith("A")?0:1);
        a.tableEntry(l3,0,name.startsWith("CPU.map")?PAGE|0x747L|(3L<<53):0);
        invalidate(a);
    }
    static void shared(RuntimeArm64 a,String name){
        if(name.equals("Shared.fence")){a.emit(0xd5033bbf);return;}
        boolean load=name.equals("Shared.load");
        if(!load)a.push(1);
        a.call("cap_u64");a.imm(1,a.user?257*512:512);a.cmp(0,1);a.bc(RuntimeArm64.HS,"trap");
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
    void dispatch(RuntimeArm64 a,String op){
        String end=a.fresh("dispatch_end");
        for(int i=2;i<slots();i++){
            String next=a.fresh("next_slot");
            a.imm(3,context(i));a.ld(4,3,296);
            if(op.equals("CPU.create")){
                a.zeroCmp(4);a.bc(RuntimeArm64.NE,next);
                // Clear the previous tenant's entire frame and private memory.
                a.imm(5,RAM[i]);a.imm(6,RAM[i]+7L*BLOCK);
                String clear=a.fresh("scrub");a.label(clear);
                a.st(31,5,0);a.addi(5,5,8);a.cmp(5,6);a.bc(RuntimeArm64.LO,clear);
                for(int k=0;k<=288;k+=8)a.st(31,3,k);
                a.imm(5,grant(i));a.imm(6,grant(i)+4096);
                String wipe=a.fresh("wipe_grants");a.label(wipe);a.st(31,5,0);
                a.addi(5,5,8);a.cmp(5,6);a.bc(RuntimeArm64.LO,wipe);
                a.tableEntry(context(i),32,0x80000000L);
                a.tableEntry(context(i),33,0x340);
                a.tableEntry(context(i),31,0x805fffd0L);
                a.imm(5,VALUE+8);a.ld(0,5,0);a.addi(0,0,2);
                a.zeroCmp(0);a.bc(RuntimeArm64.MI,"trap");
                a.st(0,5,0);a.addi(0,0,1);a.st(0,3,296);a.st(31,3,304);
            }else{
                a.zeroCmp(4);a.bc(RuntimeArm64.EQ,next);
                a.cmp(0,4);a.bc(RuntimeArm64.NE,next);
                if(op.equals("CPU.release")){a.st(31,3,296);a.imm(0,1);}
                else if(op.equals("CPU.reply")){
                    a.ld(4,3,304);a.zeroCmp(4);a.bc(RuntimeArm64.EQ,next);
                    a.push(3);a.mov(0,1);a.call("cap_u64");a.pop(3);
                    a.st(0,3,0);a.st(31,3,304);a.imm(0,1);
                }
                else{a.ld(4,3,304);a.zeroCmp(4);a.bc(RuntimeArm64.NE,next);a.mov(0,1);a.call("enter"+i);a.call("num_encode");}
            }
            a.branch(end);a.label(next);
        }
        if(op.equals("CPU.resume"))a.numberLiteral(-1);
        else a.imm(0,op.equals("CPU.create")?1:0);
        a.label(end);
    }
    void emit(RuntimeArm64 a){
        if(secondary!=null){
            long entry=Arm64.LOAD+a.a.code.size()*4L;
            a.emit(0xd5034fdf); // secondary starts with interrupts masked
            a.imm(0,Arm64.LOAD+a.labels.get("mmu_vectors")*4L);a.emit(0xd518c000);
            a.call("install_tables");
            a.imm(0,VirtBoard.WORKER);a.emit(0xd61f0000);
            a.label("cpu_start");a.emit(0xd5033f9f);
            a.imm(0,0xc4000003L);a.imm(1,1);a.imm(2,entry);a.imm(3,0);
            a.emit(0xd4000002); // PSCI CPU_ON, HVC #0
            a.zeroCmp(0);a.cset(0,RuntimeArm64.EQ);a.emit(0xd65f03c0);
        }
        for(int i=0;i<RAM.length;i++)if(i>=2||code[i]!=null){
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
        a.imm(2,4);a.cmp(0,2);a.bc(RuntimeArm64.NE,"request_event");
        a.st(2,30,304);a.imm(0,6);a.ld(1,30,0);a.branch("report");
        a.label("request_event");a.imm(2,3);a.cmp(0,2);a.bc(RuntimeArm64.NE,"byte_event");
        a.imm(0,5);a.ld(1,30,0);a.branch("report");
        a.label("byte_event");a.imm(0,4);a.ld(1,30,0);a.imm(2,255);a.andReg(1,1,2);a.branch("report");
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
