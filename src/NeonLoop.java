import java.util.*;

/** Optional EL1 AdvSIMD lowering. No vector state in EL0 or secondary images. */
final class NeonLoop {
    private final RuntimeArm64 a;
    NeonLoop(RuntimeArm64 a){this.a=a;}
    void enable(){
        a.emit(0xd5381049);a.emit(0x926af929);a.emit(0xb26c0129); // FPEN=01
        a.emit(0xd5181049);a.emit(0xd5033fdf);
    }
    void bulk(boolean fill){
        String loop=a.fresh("pairs"),tail=a.fresh("tail");
        a.imm(7,2);
        if(fill)a.emit(0x4e080d40); // DUP v0.2d,x10
        a.label(loop);a.cmp(3,7);a.bc(RuntimeArm64.LO,tail);
        if(fill)a.emit(0x3c810480);
        else{a.emit(0x3cc10480);a.emit(0x3c8104a0);}
        a.subi(3,3,2);a.branch(loop);a.label(tail);
    }
    private record Series(String array,long scale,long bias,long mask){}
    private Node l(Node n){return n.children().getFirst();}
    private Node r(Node n){return n.children().getLast();}
    private boolean op(Node n,String key){return n.tag().equals("binary")&&n.value().equals(key);}
    private boolean id(Node n,String name){return n.tag().equals("name")&&name.equals(n.value());}
    private boolean local(Node n){return n.tag().equals("name")&&a.assigned.contains(n.value())&&a.types.get(n.value())==RuntimeArm64.Ty.INT;}
    private Series series(Node stmt,String i){
        if(!stmt.tag().equals("assign")||!"=".equals(stmt.value()))return null;
        Node dest=l(stmt),rem=r(stmt);
        if(!dest.tag().equals("index")||!l(dest).tag().equals("name")||!id(r(dest),i))return null;
        String name=l(dest).value();
        if(!a.assigned.contains(name)||!a.uniqueSlots.containsKey(name)||a.types.get(name)!=RuntimeArm64.Ty.ARRAY)return null;
        // Guarded i, scale and bias are at most 30 bits. Even the
        // unmasked affine result therefore fits a tagged small integer.
        long mask=-1;
        Node term=rem;
        if(op(term,"%")){
            Long d=a.compactLiteral(r(term));
            if(d==null||d==0||(d&(d-1))!=0)return null;
            mask=2*d-1;term=l(term);
        }
        long bias=0,scale=1;
        if(op(term,"+")){
            Long b=a.compactLiteral(r(term));
            if(b==null||b>0x3fffffffL)return null;
            bias=b;term=l(term);
        }
        if(op(term,"*")){
            Long k=a.compactLiteral(r(term));
            if(k==null||k>0x3fffffffL)return null;
            scale=k;term=l(term);
        }
        return id(term,i)?new Series(name,scale,bias,mask):null;
    }
    private void read(Node n,int reg,String slow){
        a.ld(reg,29,a.slots.get(n.value()));a.emit(0xf240001f|(reg<<5));a.bc(RuntimeArm64.EQ,slow);
        a.cmp(reg,15);a.bc(RuntimeArm64.HI,slow);a.asr1(reg,reg);
    }
    void attempt(Node loop,String exit){
        Node test=l(loop),block=r(loop);
        if(!a.optStep()||!op(test,"<")||!local(l(test))||!block.tag().equals("block")||
           block.children().size()<2||block.children().size()>3)return;
        String i=l(test).value();
        Long n=a.compactLiteral(r(test));if(n==null?!local(r(test)):n>0x3fffffffL)return;
        Node inc=r(block);
        if(!inc.tag().equals("expression")||!l(inc).tag().equals("postfix")||
           !"++".equals(l(inc).value())||!id(l(l(inc)),i))return;
        List<Series> streams=new ArrayList<>();
        for(Node stmt:block.children().subList(0,block.children().size()-1)){
            Series s=series(stmt,i);if(s==null||(!streams.isEmpty()&&streams.getFirst().array.equals(s.array)))return;
            streams.add(s);
        }
        String slow=a.fresh("scalar"),head=a.fresh("pairs"),tail=a.fresh("tail"),done=a.fresh("done");
        a.imm(15,0x7fffffff);read(l(test),0,slow);
        if(n==null)read(r(test),1,slow);else a.imm(1,n);
        a.cmp(0,1);a.bc(RuntimeArm64.HS,exit);
        a.sub(2,1,0);a.imm(3,2);
        for(int j=0;j<streams.size();j++){
            Series s=streams.get(j);int ptr=11+j,v=3*j;
            a.ld(4,29,a.uniqueSlots.get(s.array));a.zeroCmp(4);a.bc(RuntimeArm64.EQ,slow);
            a.ld(ptr,29,a.slots.get(s.array));a.ld(4,ptr,0);a.cmp(4,1);a.bc(RuntimeArm64.LO,slow);
            a.imm(4,8);a.madd(ptr,0,4,ptr);a.addi(ptr,ptr,8);
            // Two adjacent encoded values. Modulo 2^k is a mask on tagged lanes.
            a.imm(4,2*s.scale);a.imm(5,2*s.bias+1);a.madd(9,0,4,5);a.add(10,9,4);
            a.emit(0x4e080d20|v);a.emit(0x4e181d40|v);
            a.imm(9,4*s.scale);a.emit(0x4e080d20|(v+1));
            if(s.mask!=-1){a.imm(9,s.mask);a.emit(0x4e080d20|(v+2));mask(v);}
        }
        a.label(head);a.cmp(2,3);a.bc(RuntimeArm64.LO,tail);
        for(int j=0;j<streams.size();j++){
            int v=3*j;
            a.emit(0x3c810400|((11+j)<<5)|v); // STR Q, post increment
            a.emit(0x4ee08400|((v+1)<<16)|(v<<5)|v);if(streams.get(j).mask!=-1)mask(v);
        }
        a.subi(2,2,2);a.branch(head);
        a.label(tail);a.zeroCmp(2);a.bc(RuntimeArm64.EQ,done);
        for(int j=0;j<streams.size();j++)a.emit(0xfd000000|((11+j)<<5)|(3*j));
        a.label(done);a.add(1,1,1);a.addi(1,1,1);a.st(1,29,a.slots.get(i));
        a.mirror(i,1);
        a.branch(exit);a.label(slow);
    }
    private void mask(int v){a.emit(0x4e201c00|((v+2)<<16)|(v<<5)|v);}
}
