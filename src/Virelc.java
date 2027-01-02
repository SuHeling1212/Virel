import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class Virelc {
    static Node parse(String s){return new Parser(new Lexer(s).run()).program();}
    static void eq(Object a,Object b){if(!Objects.equals(a,b))throw new AssertionError("expected "+b+", got "+a);}
    static void selfTest(){
        eq(parse("a = 1+2*3\n").children().get(0).children().get(1).children().get(1).value(),"*");
        eq(parse("a = 2**3**4").children().get(0).children().get(1).children().get(1).value(),"**");
        eq(parse("if x>0 { x-- }\nwhile (x>0) { x-- }\nif (x+1)>0 { x-- }").children().size(),3);
        eq(parse("class Counter {\nprivate value = 0\ninit(v) { this.value=v }\nfunc add() { this.value++ }\n}\ncounter=new Counter(1)\nio.println(counter.value)").children().size(),3);
        eq(parse("for (i=0; i<10; i++) { io.println(i) }\nfor x in [1,2,3] { io.println(x) }").children().size(),2);
        eq(parse("a={\"x\": [1, 2, 3]}\ntry { throw new Error(\"oops\") } catch error { io.println(error) }").children().size(),2);
        eq(parse("import \"mod.vir\"\nnamespace n { func add(a,b) { return a+b } }").children().size(),2);
        eq(parse("/* c */\na=0x1f\nb=0.1\nc=1.2e3\n").children().size(),3);
        for(String bad:List.of("if true {", "a=", "a=\"oops", "a=0x", "(a+b)=1", "a=1 b=2", "class if {}")){try{parse(bad);throw new AssertionError("accepted invalid source "+bad);}catch(Diagnostic ok){}}
        System.out.println("P1: 15 parser/lexer cases passed");
        Arm64.tests();
    }
    static void usage(){System.err.println("Usage: virelc --target arm64-el0 entry.vir -o app.bin [--opt-level 0..3] [--heap-mode fixed]; virelc --incremental entry.vir -o output.elf; virelc --tokens | --ast | --parse <file.vir>; virelc --target arm64-virt[-runtime] <file.vir> -o <kernel.elf> [--heap-bytes N] [--kernel-heap on|off] [--allow-hardware uart0,counter,timer] [--opt-level 0..3] [--opt-budget N] [--impact-report path] [--impact-budget N] [--native-object trusted.o] [--mmu on|off] [--mmu-probe guard|code-write|unmapped|heap-execute]; virelc --self-test");}
    public static void main(String[] args)throws Exception{
        if((args.length==5 || args.length==7 || args.length==9) && args[0].equals("--target") && args[1].equals("arm64-el0") && args[3].equals("-o")){
            Path src=Path.of(args[2]);
            boolean fixed=false, levelSeen=false;
            int level=2;
            for(int i=5;i<args.length;i+=2){
                if(!fixed && args[i].equals("--heap-mode") && args[i+1].equals("fixed")){
                    fixed=true;
                } else if(!levelSeen && args[i].equals("--opt-level") && args[i+1].matches("[0-3]")){
                    level=Integer.parseInt(args[i+1]);
                    levelSeen=true;
                } else throw new Diagnostic(1,1,"invalid or duplicate arm64-el0 option");
            }
            byte[] code=new RuntimeArm64(fixed?1<<21:1<<30,Set.of(),level,100000,true).image(new Modules(src).link(src));
            if(code.length>(1<<21))throw new IOException("EL0 image exceeds 2 MiB");
            Files.write(Path.of(args[4]),code);
            return;
        }
        if(args.length==4 && args[0].equals("--incremental") && args[2].equals("-o")){
            new Incremental().run(Path.of(args[1]),Path.of(args[3]));
            return;
        }
        try {if(args.length==1&&args[0].equals("--self-test")){selfTest();return;}if((args.length>=5&&args.length%2==1)&&args[0].equals("--target")&&(args[1].equals("arm64-virt")||args[1].equals("arm64-virt-runtime"))&&args[3].equals("-o")){Path entry=Path.of(args[2]);long heap=16777216;Set<String> hardware=new HashSet<>(),seen=new HashSet<>();int optLevel=2;long optBudget=100000,impactBudget=100000;List<Path> natives=new ArrayList<>();Path impactReport=null,taskA=null,taskB=null,worker=null;boolean mmu=false,neon=false,kernelHeap=false;String mmuProbe="";for(int i=5;i<args.length;i+=2){if(!args[1].equals("arm64-virt-runtime")||(!args[i].equals("--native-object")&&!seen.add(args[i])))throw new Diagnostic(1,1,"invalid runtime option");switch(args[i]){case "--heap-bytes"->{try{heap=Long.parseLong(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid heap budget");}if(heap<1024||heap>16777216||heap%8!=0)throw new Diagnostic(1,1,"heap budget must be 1024..16777216 bytes, divisible by 8");}case "--kernel-heap"->{if(!Set.of("on","off").contains(args[i+1]))throw new Diagnostic(1,1,"kernel heap option must be on or off");kernelHeap=args[i+1].equals("on");}case "--opt-level"->{try{optLevel=Integer.parseInt(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid optimization level");}if(optLevel<0||optLevel>3)throw new Diagnostic(1,1,"optimization level must be 0..3");}case "--opt-budget"->{try{optBudget=Long.parseLong(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid optimization budget");}if(optBudget<0||optBudget>1000000)throw new Diagnostic(1,1,"optimization budget must be 0..1000000");}case "--worker"->worker=Path.of(args[i+1]);case "--task-a"->taskA=Path.of(args[i+1]);case "--task-b"->taskB=Path.of(args[i+1]);case "--native-object"->natives.add(Path.of(args[i+1]));case "--impact-report"->impactReport=Path.of(args[i+1]);case "--impact-budget"->{try{impactBudget=Long.parseLong(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid impact budget");}if(impactBudget<0||impactBudget>1000000)throw new Diagnostic(1,1,"impact budget must be 0..1000000");}case "--neon"->{if(!Set.of("on","off").contains(args[i+1]))throw new Diagnostic(1,1,"expected --neon on or off");neon=args[i+1].equals("on");}case "--mmu"->{if(!Set.of("on","off").contains(args[i+1]))throw new Diagnostic(1,1,"MMU option must be on or off");mmu=args[i+1].equals("on");}case "--mmu-probe"->{if(!Set.of("guard","code-write","unmapped","heap-execute").contains(args[i+1]))throw new Diagnostic(1,1,"unknown MMU probe");mmuProbe=args[i+1];}case "--allow-hardware"->{for(String cap:args[i+1].split(",",-1)){if(!Set.of("uart0","counter","timer","spi").contains(cap)||!hardware.add(cap))throw new Diagnostic(1,1,"unknown or duplicate hardware permission "+cap);}}default->throw new Diagnostic(1,1,"unknown runtime option "+args[i]);}}if(kernelHeap&&(seen.contains("--heap-bytes")||mmu||natives.isEmpty()||taskA!=null||taskB!=null||worker!=null))throw new Diagnostic(1,1,"kernel heap requires board-managed MMU and native bindings; incompatible with fixed heap or embedded tasks");RuntimeArm64 compiler=args[1].equals("arm64-virt-runtime")?new RuntimeArm64(kernelHeap?1L<<30:heap,hardware,optLevel,optBudget,false,false,kernelHeap):null;if(!mmu&& !mmuProbe.isEmpty())throw new Diagnostic(1,1,"MMU probes require --mmu on");if(taskA!=null||taskB!=null||worker!=null){
            if(taskA==null||compiler==null||!mmu||!hardware.contains("timer"))throw new Diagnostic(1,1,"tasks require runtime, --task-a, --mmu on and timer");
            compiler.tasks=new UserContext(taskA,taskB,optLevel,optBudget);
            if(worker!=null)compiler.tasks.worker(worker,optLevel,optBudget);
        }if(compiler!=null){if(!natives.isEmpty())compiler.nativeObject=NativeObject.link(natives);if(kernelHeap){for(String binding:List.of("native.kernelHeapGrow","native.kernelHeapTrim","native.kernelHeapEnsure","native.kernelHeapHole")){var e=compiler.nativeObject.exports.get(binding);if(e==null||e.arity()!=2||e.signed())throw new Diagnostic(1,1,"missing unsigned board binding "+binding);}}if(neon&&!mmu)throw new Diagnostic(1,1,"NEON requires --mmu on");compiler.neon=neon;compiler.mmuEnabled=mmu;compiler.mmuProbe=mmuProbe;}Node linked=compiler!=null?new Modules(entry).link(entry):parse(Files.readString(entry,StandardCharsets.UTF_8));byte[] output=Arm64.elf(compiler!=null?compiler.image(linked):new Arm64().image(linked));if(impactReport!=null){if(impactReport.toAbsolutePath().normalize().equals(Path.of(args[4]).toAbsolutePath().normalize())||impactReport.toAbsolutePath().normalize().equals(entry.toAbsolutePath().normalize()))throw new Diagnostic(1,1,"impact report must have its own output path");Files.writeString(impactReport,new Impact(impactBudget).run(linked),StandardCharsets.UTF_8);}Files.write(Path.of(args[4]),output);System.out.println("AArch64 ELF: "+args[4]+" ("+output.length+" bytes)");if(compiler!=null)System.out.println("Optimization O"+optLevel+": rules="+compiler.ruleHits+", folds="+compiler.foldHits+", DAG reuse="+compiler.dagHits+", budget remaining="+compiler.optBudget);return;}if(args.length!=2){usage();System.exit(2);}String s=Files.readString(Path.of(args[1]),StandardCharsets.UTF_8);switch(args[0]){case "--tokens"->new Lexer(s).run().forEach(System.out::println);case "--ast"->System.out.print(parse(s).dump());case "--parse"->{parse(s);System.out.println("Syntax OK: "+args[1]);}default->{usage();System.exit(2);}}}catch(Diagnostic e){System.err.println((e.located?"":args.length>2&&args[0].equals("--target")?args[2]+":":args.length>1?args[1]+":":"")+e.getMessage());System.exit(1);}
    }
}
