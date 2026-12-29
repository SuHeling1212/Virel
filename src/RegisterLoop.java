import java.util.*;

/**
 * A guarded loop version for straight-line integer recurrences and contiguous
 * buffers. The original body still compiles and checks all source semantics.
 * Live-ins own a register until commit, so a failed guard can resume at the
 * current iteration without replaying a store. No calls or GC in this region.
 */
final class RegisterLoop {
    private static final long MAX=(1L<<30)-1;
    private static final class Reject extends RuntimeException {}
    private final RuntimeArm64 a;
    private final Map<String,Integer> inputs=new LinkedHashMap<>(),arrays=new LinkedHashMap<>();
    private final Map<String,Value> values=new LinkedHashMap<>(),writes=new LinkedHashMap<>();
    private final Map<Long,Integer> literals=new LinkedHashMap<>();
    private final List<Runnable> body=new ArrayList<>();
    private final BitSet used=new BitSet(),everUsed=new BitSet();
    private final Set<Integer> pinned=new HashSet<>();
    private final String slow,retry;
    private String index;
    private long indexMax=MAX;
    private record Element(String array,int offset){}
    private final Map<Element,Value> elements=new HashMap<>();
    private final Map<String,Integer> lastOffset=new HashMap<>();
    private int firstIndex;
    private int offset(Node subscript){
        int delta=0;
        if(subscript.tag().equals("binary")){
            need(Set.of("+","-").contains(subscript.value()));
            Long c=a.compactLiteral(right(subscript));
            need(c!=null&&c<=4094);
            delta=c.intValue()*(subscript.value().equals("+")?1:-1);
            subscript=left(subscript);
        }
        need(subscript.tag().equals("name")&&subscript.value().equals(index));
        return delta;
    }
    private record Value(int reg,long max){}
    RegisterLoop(RuntimeArm64 backend){
        a=backend;slow=a.fresh("scalar");retry=a.fresh("resume");
    }
    private static void need(boolean condition){if(!condition)throw new Reject();}
    private static Node left(Node n){return n.children().getFirst();}
    private static Node right(Node n){return n.children().getLast();}
    private int take(){
        int r=used.nextClearBit(0);need(r<15);used.set(r);everUsed.set(r);return r;
    }
    private int pin(){int r=everUsed.nextClearBit(0);need(r<15);used.set(r);everUsed.set(r);pinned.add(r);return r;}
    private void drop(int r){
        if(!pinned.contains(r)&&values.values().stream().noneMatch(v->v.reg==r)
            &&writes.values().stream().noneMatch(v->v.reg==r))used.clear(r);
    }
    private Value literal(long v){
        return new Value(literals.computeIfAbsent(v,k->pin()),v);
    }
    private Value input(String key){
        need(a.assigned.contains(key)&&a.types.get(key)==RuntimeArm64.Ty.INT&&!a.consts.containsKey(key));
        return new Value(inputs.computeIfAbsent(key,k->pin()),key.equals(index)?indexMax:MAX);
    }
    private int array(Node n,boolean store){
        need(n.tag().equals("index")&&left(n).tag().equals("name"));
        int delta=offset(right(n));
        need(!store||delta==0);
        firstIndex=Math.max(firstIndex,-delta);
        lastOffset.merge(left(n).value(),delta,Math::max);
        String key=left(n).value();
        need(a.assigned.contains(key)&&a.types.get(key)==RuntimeArm64.Ty.ARRAY&&!writes.containsKey(key));
        return arrays.computeIfAbsent(key,k->pin());
    }
    private Value expr(Node n){
        need(a.optStep());
        if(n.tag().equals("name")){
            Value v=values.get(n.value());return v!=null?v:input(n.value());
        }
        Long c=a.compactLiteral(n);
        if(c!=null){
            if(literals.size()<3||literals.containsKey(c))return literal(c);
            int r=take();body.add(()->a.imm(r,c));return new Value(r,c);
        }
        if(n.tag().equals("index")){
            int arr=array(n,false),i=inputs.get(index),delta=offset(right(n));
            Element name=new Element(left(n).value(),delta);
            if(elements.containsKey(name))return elements.get(name);
            int r=take();
            body.add(()->{
                a.imm(16,8);
                if(delta<0){a.subi(17,i,-delta);a.madd(16,17,16,arr);}
                else a.madd(16,i,16,arr);
                a.ld(r,16,8*(1+Math.max(0,delta)));decode(r,retry);
            });
            Value element=new Value(r,MAX);
            elements.put(name,element);pinned.add(r);return element;
        }
        need(n.tag().equals("binary"));
        Value x=expr(left(n));
        int l=x.reg;
        Long d=a.compactLiteral(right(n));
        if(n.value().equals("%")&&d!=null&&d>x.max)return x;
        Value y;
        int dst;
        long max;
        if(n.value().equals("%")&&d!=null&&d>0&&(d&(d-1))==0){
            y=literal(d-1);dst=take();max=d-1;
            body.add(()->a.andReg(dst,l,y.reg));
        }else{
            y=expr(right(n));dst=take();int r=y.reg;
            switch(n.value()){
                case "+"->{max=Math.addExact(x.max,y.max);body.add(()->a.add(dst,l,r));}
                case "*"->{max=Math.multiplyExact(x.max,y.max);body.add(()->a.madd(dst,l,r,31));}
                case "%"->{
                    need(y.max>0);max=y.max-1;
                    body.add(()->{
                        if(d==null){a.zeroCmp(r);a.bc(RuntimeArm64.EQ,retry);}
                        a.udiv(16,l,r);a.msub(dst,16,r,l);
                    });
                }
                case ">>"->{
                    need(d!=null&&d<63);max=x.max>>d;
                    body.add(()->a.asrv(dst,l,r));
                }
                default->throw new Reject();
            }
        }
        need(max<(1L<<62));
        drop(l);drop(y.reg);return new Value(dst,max);
    }
    void attempt(Node loop,String exit){
        try{plan(loop,exit);}catch(Reject|ArithmeticException ignored){if(a.optLevel>=2)new GuardedLoop(a).attempt(loop,exit);}
    }
    private void plan(Node loop,String exit){
        Node cond=left(loop),block=right(loop);
        need(cond.tag().equals("binary")&&Set.of("<","<=").contains(cond.value())&&left(cond).tag().equals("name"));
        need(block.tag().equals("block")&&block.children().size()>=2&&block.children().size()<=20);
        boolean inclusive=cond.value().equals("<=");
        index=left(cond).value();
        Node inc=right(block);need(inc.tag().equals("expression"));inc=left(inc);
        need(inc.tag().equals("postfix")&&inc.value().equals("++")&&left(inc).tag().equals("name")&&left(inc).value().equals(index));
        int counter=input(index).reg;
        Node bound=right(cond);Long b=a.compactLiteral(bound);
        String lengthOf=bound.tag().equals("unary")&&bound.value().equals("#")&&left(bound).tag().equals("name")
                ?left(bound).value():null;
        Value limit;
        if(lengthOf!=null){
            // Only element stores are admitted; neither they nor COW change length.
            need(a.assigned.contains(lengthOf)&&a.types.get(lengthOf)==RuntimeArm64.Ty.ARRAY
                    &&!a.consts.containsKey(lengthOf));
            limit=new Value(pin(),MAX);
        }else{
            need((bound.tag().equals("name")&&!index.equals(bound.value()))||(b!=null&&b<=MAX));
            limit=expr(bound);
        }
        // The unsigned entry guard and unit stride prove this for every body execution.
        if(b!=null&&b>0)indexMax=inclusive?b:b-1;
        for(Node n:block.children().subList(0,block.children().size()-1)){
            need(n.tag().equals("assign")&&n.value().equals("="));
            Node target=left(n);Value v=expr(right(n));
            if(target.tag().equals("index")){
                array(target,true);String key=left(target).value();
                need(a.uniqueSlots.containsKey(key));writes.put(key,v);
            }else{
                String key=target.value();
                need(target.tag().equals("name")&&!index.equals(key)&&!key.equals(bound.value())
                    &&!a.consts.containsKey(key)&&!values.containsKey(key));
                if(a.assigned.contains(key))input(key);
                values.put(key,v);
            }
        }
        // Keep short, cheap counted loops on the compact scalar path.
        if(b!=null&&b<=128&&arrays.isEmpty()&&body.size()<=1)throw new Reject();
        // Only previously assigned variables survive the loop. Reserve their
        // starting values until every guard for the iteration has passed.
        for(var e:values.entrySet())if(inputs.containsKey(e.getKey())){
            Value v=e.getValue();need(!inputs.containsValue(v.reg));
            if(v.max>MAX)body.add(()->{a.cmp(v.reg,15);a.bc(RuntimeArm64.HI,retry);});
        }
        String head=a.fresh("register_loop");
        a.imm(15,MAX);
        inputs.forEach((name,r)->{a.readLocal(r,name);decode(r,slow);});
        literals.forEach((k,r)->a.imm(r,k));
        if(lengthOf!=null){
            a.readLocal(16,lengthOf);
            a.ld(limit.reg,16,0);
            a.cmp(limit.reg,15);a.bc(RuntimeArm64.HI,slow);
        }
        a.cmp(counter,limit.reg);a.bc(inclusive?RuntimeArm64.HI:RuntimeArm64.HS,exit);
        if(firstIndex>0){a.imm(16,firstIndex);a.cmp(counter,16);a.bc(RuntimeArm64.LO,slow);}
        arrays.forEach((name,r)->{
            a.ld(r,29,a.slots.get(name));
            // The entry guard bounds limit by MAX. The exclusive end
            // plus the largest offset fits even when the loop is inclusive.
            int extra=lastOffset.get(name)+(inclusive?1:0);
            if(!name.equals(lengthOf)||extra>0){
                a.ld(16,r,0);
                if(extra>0)a.addi(17,limit.reg,extra);
                else if(extra<0)a.subi(17,limit.reg,-extra);
                a.cmp(16,extra==0?limit.reg:17);a.bc(RuntimeArm64.LO,slow);
            }
            if(writes.containsKey(name)){a.ld(16,29,a.uniqueSlots.get(name));a.zeroCmp(16);a.bc(RuntimeArm64.EQ,slow);}
        });
        a.label(head);body.forEach(Runnable::run);
        writes.forEach((name,v)->{
            a.imm(16,8);a.madd(16,counter,16,arrays.get(name));encode(v.reg);a.st(17,16,8);
        });
        values.forEach((name,v)->{
            if(inputs.containsKey(name))a.mov(inputs.get(name),v.reg);
        });
        a.addi(counter,counter,1);a.cmp(counter,limit.reg);a.bc(inclusive?RuntimeArm64.LS:RuntimeArm64.LO,head);
        spill();a.branch(exit);a.label(retry);spill();a.label(slow);
    }
    private void decode(int reg,String fail){
        a.emit(0xf240001f|(reg<<5));a.bc(RuntimeArm64.EQ,fail);
        a.asr1(reg,reg);a.cmp(reg,15);a.bc(RuntimeArm64.HI,fail);
    }
    private void encode(int r){a.add(17,r,r);a.addi(17,17,1);}
    private void spill(){
        inputs.forEach((name,r)->{
            if(name.equals(index)||values.containsKey(name)){
                encode(r);a.st(17,29,a.slots.get(name));a.mirror(name,17);
            }
        });
    }
}
