import java.util.*;

/**
 * Call-free loops with one induction variable, optional early exit and
 * at most one element store. Plan before emission. Each iteration commits
 * only after all guards, so the scalar loop can resume without replay.
 */
final class GuardedLoop {
    private static final long MAX=(1L<<30)-1;
    private static final class Reject extends RuntimeException {}
    private final RuntimeArm64 a;
    private final List<Runnable> entry=new ArrayList<>(), body=new ArrayList<>();
    private final Map<String,Integer> locals=new LinkedHashMap<>(), arrays=new HashMap<>();
    private final Map<Long,Integer> constants=new HashMap<>();
    private final Map<List<Object>,Integer> common=new HashMap<>();
    private final String slow,retry,done,head;
    private int next;
    private String index;
    private boolean descending;
    private int bound=-1;
    private boolean inclusive;
    private final Set<Integer> checkedBases=new HashSet<>();
    private record Value(int reg,long max) {}
    GuardedLoop(RuntimeArm64 a){
        this.a=a;
        slow=a.fresh("guard_scalar");retry=a.fresh("guard_retry");
        done=a.fresh("guard_done");head=a.fresh("guard_head");
    }
    private static void need(boolean ok){if(!ok)throw new Reject();}
    private static Node l(Node n){return n.children().getFirst();}
    private static Node r(Node n){return n.children().getLast();}
    private int take(){need(next<15);return next++;}
    private void decode(int reg,String fail){
        a.testLowBit(reg);a.bc(RuntimeArm64.EQ,fail);a.asr1(reg,reg);
        a.cmp(reg,15);a.bc(RuntimeArm64.HI,fail);
    }
    private int local(String name){
        need(a.assigned.contains(name)&&a.types.get(name)==RuntimeArm64.Ty.INT&&!a.consts.containsKey(name));
        return locals.computeIfAbsent(name,k->{
            int reg=take();
            entry.add(()->{a.readLocal(reg,k);decode(reg,slow);});
            return reg;
        });
    }
    private int address(Node n,boolean write){
        need(n.tag().equals("index")&&l(n).tag().equals("name"));
        String key=l(n).value();
        need(a.assigned.contains(key)&&a.types.get(key)==RuntimeArm64.Ty.ARRAY&&!a.consts.containsKey(key));
        int base=arrays.computeIfAbsent(key,k->{
            int reg=take();
            entry.add(()->a.ld(reg,29,a.slots.get(k)));
            return reg;
        });
        if(write){
            Integer flag=a.uniqueSlots.get(key);need(flag!=null);
            entry.add(()->{a.ld(16,29,flag);a.zeroCmp(16);a.bc(RuntimeArm64.EQ,slow);});
        }
        Value sub=expr(r(n));
        int i=sub.reg;
        // Direct indices below an invariant limit, or descending indices
        // and their predecessors, need a single upper check at entry.
        int counter=locals.get(index);
        boolean previous=descending&&r(n).tag().equals("binary")&&r(n).value().equals("-")
                &&l(r(n)).tag().equals("name")&&index.equals(l(r(n)).value())
                &&Long.valueOf(1).equals(a.compactLiteral(r(r(n))));
        boolean proven=(bound>=0&&i==counter)||previous;
        if(proven&&checkedBases.add(base)){
            entry.add(()->{
                a.ld(16,base,0);a.cmp(16,bound);
                a.bc(inclusive?RuntimeArm64.LS:RuntimeArm64.LO,slow);
            });
        }
        return common.computeIfAbsent(List.of("addr",base,i),k->{
            int reg=take();
            body.add(()->{
                if(!proven){a.ld(16,base,0);a.cmp(i,16);a.bc(RuntimeArm64.HS,retry);}
                a.a.slotAddress(reg,base,i);
            });
            return reg;
        });
    }
    private Value expr(Node n){
        need(a.optStep());
        if(n.tag().equals("name"))return new Value(local(n.value()),MAX);
        Long c=a.compactLiteral(n);
        if(c!=null){
            need(c<=MAX);
            return new Value(constants.computeIfAbsent(c,k->{
                int reg=take();entry.add(()->a.imm(reg,k));return reg;
            }),c);
        }
        if(n.tag().equals("index")){
            int addr=address(n,false);
            return new Value(common.computeIfAbsent(List.of("load",addr),k->{
                int reg=take();body.add(()->{a.ld(reg,addr,8);decode(reg,retry);});return reg;
            }),MAX);
        }
        need(n.tag().equals("binary"));
        Value x=expr(l(n)),y=expr(r(n));
        int p=x.reg,q=y.reg;
        long max=switch(n.value()){
            case "+"->Math.addExact(x.max,y.max);
            case "-"->x.max;
            case "*"->Math.multiplyExact(x.max,y.max);
            case "%"->y.max;
            default->throw new Reject();
        };
        need(max<(1L<<62));
        int reg=common.computeIfAbsent(List.of(n.value(),p,q),k->{
            int out=take();
            body.add(()->{
                switch(n.value()){
                    case "+"->a.add(out,p,q);
                    case "-"->{a.subs(out,p,q);a.bc(RuntimeArm64.LO,retry);}
                    case "*"->a.madd(out,p,q,31);
                    case "%"->{
                        a.zeroCmp(q);a.bc(RuntimeArm64.EQ,retry);
                        a.udiv(16,p,q);a.msub(out,16,q,p);
                    }
                }
            });
            return out;
        });
        return new Value(reg,max);
    }
    private void test(Node n,boolean stopOnTrue){
        need(n.tag().equals("binary")&&a.optStep());
        if(n.value().equals("and")&&!stopOnTrue){
            test(l(n),false);test(r(n),false);return;
        }
        int cc=switch(n.value()){
            case "<"->RuntimeArm64.LO;case ">"->RuntimeArm64.HI;
            case "<="->RuntimeArm64.LS;case ">="->RuntimeArm64.HS;
            case "=="->RuntimeArm64.EQ;case "!="->RuntimeArm64.NE;
            default->throw new Reject();
        };
        Value x=expr(l(n)),y=expr(r(n));
        body.add(()->{a.cmp(x.reg,y.reg);a.bc(stopOnTrue?cc:cc^1,done);});
    }
    private void spill(int i){
        a.add(17,i,i);a.addi(17,17,1);
        a.st(17,29,a.slots.get(index));a.mirror(index,17);
    }
    void attempt(Node loop,String exit){
        try{plan(loop,exit);}catch(Reject|ArithmeticException ignored){}
    }
    private void plan(Node loop,String exit){
        List<Node> statements=r(loop).children();
        need(statements.size()>=1&&statements.size()<=3);
        Node last=statements.getLast();
        boolean postfix=last.tag().equals("expression")&&l(last).tag().equals("postfix");
        if(postfix)last=l(last);
        need(postfix||last.tag().equals("assign")&&last.value().equals("="));
        need(l(last).tag().equals("name"));
        index=l(last).value();
        int i=local(index);
        Node cond=l(loop);
        if(cond.tag().equals("binary")&&cond.value().equals("and"))cond=l(cond);
        if(cond.tag().equals("binary")&&l(cond).tag().equals("name")&&index.equals(l(cond).value())){
            if(postfix&&last.value().equals("--")){
                descending=true;bound=i;inclusive=true;
            }else if(Set.of("<","<=").contains(cond.value())&&
                    (r(cond).tag().equals("name")&&!index.equals(r(cond).value())||a.compactLiteral(r(cond))!=null)){
                bound=expr(r(cond)).reg;inclusive=cond.value().equals("<=");
            }
        }
        test(l(loop),false);
        int pos=0;
        Node first=statements.getFirst();
        if(first.tag().equals("if")){
            need(first.children().size()==2&&r(first).children().size()==1&&l(r(first)).tag().equals("break"));
            test(l(first),true);pos++;
        }
        Runnable store=()->{};
        if(pos<statements.size()-1){
            Node s=statements.get(pos++);
            need(s.tag().equals("assign")&&s.value().equals("="));
            int addr=address(l(s),true);
            Value value=expr(r(s));
            // No load in the update may see the old value after a store.
            need(postfix||!containsIndex(r(last)));
            Long fixed=a.compactLiteral(r(s));
            if(fixed!=null){
                int encoded=take();
                entry.add(()->a.imm(encoded,(fixed<<1)|1));
                store=()->a.st(encoded,addr,8);
            }else store=()->{a.add(17,value.reg,value.reg);a.addi(17,17,1);a.st(17,addr,8);};
        }
        need(pos==statements.size()-1);
        int update;
        if(postfix){
            boolean inc=last.value().equals("++");need(inc||last.value().equals("--"));
            update=take();
            body.add(()->{if(inc)a.addi(update,i,1);else a.subi(update,i,1);});
        }else update=expr(r(last)).reg;
        need(!arrays.isEmpty()||first.tag().equals("if")||!postfix);
        a.imm(15,MAX);entry.forEach(Runnable::run);
        a.label(head);body.forEach(Runnable::run);
        a.cmp(update,15);a.bc(RuntimeArm64.HI,retry);
        store.run();a.mov(i,update);a.branch(head);
        a.label(done);spill(i);a.branch(exit);
        a.label(retry);spill(i);a.label(slow);
    }
    private boolean containsIndex(Node n){
        need(a.optStep());
        return n.tag().equals("index")||n.children().stream().anyMatch(this::containsIndex);
    }
}
