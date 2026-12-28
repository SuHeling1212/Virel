import java.util.*;

/** LLVM trip-count proposal with a runtime domain guard. The source loop
 * remains the slow path, including fractional limits and boxed inputs. */
record DynamicSum(String index,String sum,String limit,long step) {
    static DynamicSum match(RuntimeArm64 a,Node loop){
        if(!loop.tag().equals("while"))return null;
        Node test=loop.children().getFirst(),body=loop.children().getLast();
        if(!test.tag().equals("binary")||!test.value().equals("<")||
           !body.tag().equals("block")||body.children().size()!=2)return null;
        Node i=test.children().getFirst(),n=test.children().getLast();
        if(!i.tag().equals("name")||!n.tag().equals("name"))return null;
        Node set=body.children().getFirst(),inc=body.children().getLast();
        if(!inc.tag().equals("expression")||!set.tag().equals("assign")||!set.value().equals("="))return null;
        Node post=inc.children().getFirst(),s=set.children().getFirst(),add=set.children().getLast();
        if(!post.tag().equals("postfix")||!post.value().equals("++")||
           !same(i,post.children().getFirst())||!s.tag().equals("name")||
           !add.tag().equals("binary")||!add.value().equals("+")||!same(s,add.children().getFirst()))return null;
        if(same(i,s)||same(i,n)||same(s,n))return null;
        Long k=a.compactLiteral(add.children().getLast());
        return k!=null&&k>0&&k<(1L<<30)?new DynamicSum(i.value(),s.value(),n.value(),k):null;
    }
    private static boolean same(Node x,Node y){return y.tag().equals("name")&&x.value().equals(y.value());}
    String ir(int id){
        return """
            define i64 @dynID(i32 %n) {
            entry:
              %end = zext i32 %n to i64
              br label %loop
            loop:
              %i = phi i64 [0, %entry], [%next, %body]
              %s = phi i64 [0, %entry], [%sum, %body]
              %cmp = icmp ult i64 %i, %end
              br i1 %cmp, label %body, label %exit
            body:
              %next = add i64 %i, 1
              %sum = add i64 %s, STEP
              br label %loop
            exit:
              ret i64 %s
            }
            """.replace("ID",""+id).replace("STEP",""+step);
    }
    boolean verified(String out,int id){
        int start=out.indexOf("@dyn"+id+"(i32 %n)");
        int end=out.indexOf("\n}",start);
        if(start<0||end<0)return false;
        // For any accepted form emit only the independently derived n*k.
        String body=out.substring(start,end).replaceAll("\\s+"," ");
        if(!body.contains("%end = zext i32 %n to i64 "))return false;
        if(step==1)return body.endsWith("ret i64 %end");
        String op=(step&(step-1))==0?"shl":"mul";
        long arg=op.equals("shl")?Long.numberOfTrailingZeros(step):step;
        return body.matches(".*%0 = "+op+" (nuw )?(nsw )?i64 %end, "+arg+" ret i64 %0");
    }
    void emit(RuntimeArm64 a,String exit){
        for(String name:List.of(index,sum,limit))
            if(!a.assigned.contains(name)||a.types.get(name)!=RuntimeArm64.Ty.INT||a.consts.containsKey(name))return;
        String slow=a.fresh("dynamic_fallback");
        a.readLocal(0,limit);a.readLocal(1,index);a.readLocal(2,sum);
        a.andReg(3,0,1);a.andReg(3,3,2);a.testLowBit(3);a.bc(RuntimeArm64.EQ,slow);
        // Compare signed tags before subtracting. The positive difference
        // fits unsigned 64 bits even when the endpoints straddle zero.
        a.cmp(0,1);a.bc(RuntimeArm64.LE,exit);
        a.sub(1,0,1);
        a.imm(3,1L<<33);a.cmp(1,3);a.bc(RuntimeArm64.HS,slow);
        // Twice the LLVM trip count times step fits signed 64 bits.
        // Guard the tagged seed addition before committing either variable.
        a.imm(3,step);a.madd(1,1,3,31);
        a.adds(1,1,2);a.bc(RuntimeArm64.VS,slow);
        a.st(0,29,a.slots.get(index));a.st(1,29,a.slots.get(sum));
        a.mirror(index,0);
        a.mirror(sum,1);
        a.branch(exit);a.label(slow);
    }
}
