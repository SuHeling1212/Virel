import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** Version pure, bounded affine recurrences. The normal loop remains reachable
 * for fractions, negatives, boxed integers, and values beyond the proof. */
final class ModLoop {
    static final long MAX=(1L<<30)-1;
    final RuntimeArm64 a;
    ModLoop(RuntimeArm64 a){this.a=a;}
    private static Node child(Node n,int i){return n.children().get(i);}
    private static boolean op(Node n,String s){return n.tag().equals("binary")&&s.equals(n.value());}
    private boolean local(Node n){
        return n.tag().equals("name")&&a.assigned.contains(n.value())&&!a.consts.containsKey(n.value())
            &&a.types.get(n.value())==RuntimeArm64.Ty.INT;
    }
    private record Affine(BigInteger x,BigInteger i,BigInteger bias){
        Affine plus(Affine b){return new Affine(x.add(b.x),i.add(b.i),bias.add(b.bias));}
        Affine times(BigInteger m){return new Affine(x.multiply(m),i.multiply(m),bias.multiply(m));}
        boolean fits(){
            // Nonnegative coefficients. Every intermediate must also pass this
            // check, even if later multiplied by zero.
            return x.add(i).multiply(valueOf(MAX)).add(bias).bitLength()<=62;
        }
    }
    private String state,index;
    private Affine parse(Node n,int depth){
        if(depth>12||!a.optStep())return null;
        Long literal=a.compactLiteral(n);
        if(literal!=null)return new Affine(ZERO,ZERO,valueOf(literal));
        if(local(n)){
            if(n.value().equals(state))return new Affine(ONE,ZERO,ZERO);
            if(n.value().equals(index))return new Affine(ZERO,ONE,ZERO);
        }
        if(!op(n,"+")&&!op(n,"*"))return null;
        Affine l=parse(child(n,0),depth+1),r=parse(child(n,1),depth+1);
        if(l==null||r==null)return null;
        Affine out;
        if(op(n,"+"))out=l.plus(r);
        else if(l.x.signum()==0&&l.i.signum()==0)out=r.times(l.bias);
        else if(r.x.signum()==0&&r.i.signum()==0)out=l.times(r.bias);
        else return null;
        return out.fits()?out:null;
    }
    private Node single(Node n){
        if(n.tag().equals("block")&&n.children().size()==1)return child(n,0);
        return n;
    }
    private Node update(Node n){
        n=single(n);
        if(!n.tag().equals("assign")||!"=".equals(n.value())||!local(child(n,0)))return null;
        String target=child(n,0).value();
        if(target.equals(index)||(state!=null&&!state.equals(target)))return null;
        state=target;
        return op(child(n,1),"%")?child(n,1):null;
    }
    private int parity(Node test){
        if(!op(test,"==")||!Long.valueOf(0).equals(a.compactLiteral(child(test,1))))return -1;
        Node rem=child(test,0);
        if(!op(rem,"%")||!Long.valueOf(2).equals(a.compactLiteral(child(rem,1)))||!local(child(rem,0)))return -1;
        String key=child(rem,0).value();
        return key.equals(state)?0:key.equals(index)?1:-1;
    }
    void attempt(Node loop,String exit){
        if(!a.optStep())return;
        Node guard=child(loop,0),body=child(loop,1);
        if(!op(guard,"<")||!local(child(guard,0))||!body.tag().equals("block")||body.children().size()!=2)return;
        index=child(guard,0).value();
        Node end=child(guard,1),inc=child(body,1);
        if(!inc.tag().equals("expression"))return;
        inc=child(inc,0);
        if(!inc.tag().equals("postfix")||!"++".equals(inc.value())||!local(child(inc,0))||
            !child(inc,0).value().equals(index))return;
        Node stmt=child(body,0),yes,no;
        int bit=-1;
        if(stmt.tag().equals("if")&&stmt.children().size()==3){
            yes=update(child(stmt,1));no=update(child(stmt,2));
            bit=parity(child(stmt,0));if(bit<0)return;
        }else yes=no=update(stmt);
        if(yes==null||no==null)return;
        Long d=a.compactLiteral(child(yes,1)),limit=a.compactLiteral(end);
        if(d==null||d<2||d>MAX+1||!d.equals(a.compactLiteral(child(no,1))))return;
        if(limit==null?(!local(end)||end.value().equals(index)||end.value().equals(state)):limit>MAX)return;
        Affine l=parse(child(yes,0),0),r=parse(child(no,0),0);
        if(l==null||r==null)return;
        emit(loop,exit,end,limit,d,bit,l,r);
    }
    private void read(String name,int reg,Node site,String slow){
        a.ld(reg,29,a.slot(name,site));
        a.emit(0xf240001f|(reg<<5));a.bc(RuntimeArm64.EQ,slow);
        a.cmp(reg,15);a.bc(RuntimeArm64.HI,slow); // unsigned excludes negatives
        a.asr1(reg,reg);
    }
    private void write(String name,int reg,Node site){
        a.add(reg,reg,reg);a.addi(reg,reg,1);
        a.st(reg,29,a.slot(name,site));
        if(name.equals(a.hotLocal))a.mov(18,reg);
    }
    private void emit(Node loop,String exit,Node end,Long limit,long d,int bit,Affine l,Affine r){
        String slow=a.fresh("generic"),head=a.fresh("affine");
        a.imm(15,MAX*2+1);
        read(state,0,loop,slow);read(index,1,loop,slow);
        if(limit==null)read(end.value(),2,loop,slow);else a.imm(2,limit);
        a.cmp(1,2);a.bc(RuntimeArm64.HS,exit);
        // x' < d <= MAX+1 and i' <= limit, so the entry bounds are inductive.
        boolean mask=(d&(d-1))==0;
        a.imm(3,mask?d-1:d);
        if(!mask)a.imm(4,ExactMod.reciprocal(d));
        long[] even={l.x.longValueExact(),l.i.longValueExact(),l.bias.longValueExact()};
        long[] odd={r.x.longValueExact(),r.i.longValueExact(),r.bias.longValueExact()};
        for(int j=0;j<3;j++){
            a.imm(5+j,even[j]);
            if(even[j]!=odd[j])a.imm(8+j,odd[j]);
        }
        a.label(head);
        if(bit>=0)a.emit(0xf240001f|(bit<<5));
        int[] coef={5,6,7};
        for(int j=0;j<3;j++)if(even[j]!=odd[j]){
            coef[j]=11+j;
            ExactMod.select(a,coef[j],5+j,8+j,RuntimeArm64.EQ);
        }
        a.madd(0,0,coef[0],coef[2]);
        if(even[1]==1&&odd[1]==1)a.add(0,0,1);
        else if(even[1]!=0||odd[1]!=0)a.madd(0,1,coef[1],0);
        if(mask)a.andReg(0,0,3);
        else ExactMod.reduce(a,0,3,4,14,15);
        a.addi(1,1,1);a.cmp(1,2);a.bc(RuntimeArm64.LO,head);
        write(state,0,loop);write(index,1,loop);
        a.branch(exit);a.label(slow);
    }
}
