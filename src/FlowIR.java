import java.util.*;

/**
 * Per-procedure SSA graph. Edges pass the current definitions as block parameters.
 * Values outside compact integer arithmetic are opaque. Keep their effects in source order.
 */
final class FlowIR {
    static final class Value {
        final int id;
        final String op;
        final List<Value> inputs=new ArrayList<>(),users=new ArrayList<>();
        Long number;
        boolean varying;
        Value(int id,String op){this.id=id;this.op=op;}
    }
    static final class Block {
        final int id;
        final List<Block> successors=new ArrayList<>();
        final List<Value> instructions=new ArrayList<>();
        final Map<String,Value> params=new LinkedHashMap<>(),locals=new LinkedHashMap<>();
        Block(int id){this.id=id;}
    }
    private record Loop(Block exit,Block next){}
    private static final class Limit extends RuntimeException {}
    private final RuntimeArm64 backend;
    private final Set<String> names=new LinkedHashSet<>();
    private final List<Block> blocks=new ArrayList<>();
    private final List<Value> values=new ArrayList<>();
    private final Map<Node,Value> expressions=new IdentityHashMap<>();
    private final Deque<Loop> loops=new ArrayDeque<>();
    private Block current;
    private int replacements;
    FlowIR(RuntimeArm64 backend){this.backend=backend;}
    private void tick(){if(!backend.optStep())throw new Limit();}
    private void collect(Node n){
        tick();
        if(Set.of("class","func","const").contains(n.tag()))return;
        if(n.tag().equals("assign")&&n.children().getFirst().tag().equals("name"))
            names.add(n.children().getFirst().value());
        if(n.tag().equals("foreach")||n.tag().equals("try"))names.add(n.value());
        for(Node child:n.children())collect(child);
    }
    private Value add(String op){
        tick();
        Value v=new Value(values.size(),op);
        values.add(v);
        current.instructions.add(v);
        return v;
    }
    private void use(Value v,Value input){
        tick();
        v.inputs.add(input);input.users.add(v);
    }
    private Block block(){
        tick();
        Block saved=current,b=new Block(blocks.size());
        blocks.add(b);current=b;
        for(String name:names){
            Value phi=add("phi");b.params.put(name,phi);b.locals.put(name,phi);
        }
        current=saved;return b;
    }
    private void edge(Block target){
        if(current==null)return;
        current.successors.add(target);
        for(String name:names)use(target.params.get(name),current.locals.get(name));
    }
    private Value unknown(String op){
        Value v=add(op);v.varying=true;return v;
    }
    private void invalidate(){
        for(String name:names)current.locals.put(name,unknown("clobber"));
    }
    private Value expression(Node n){
        tick();
        if(n.tag().equals("name")&&current.locals.containsKey(n.value()))return current.locals.get(n.value());
        if(n.tag().equals("number")){
            Value v=add("literal");v.number=backend.compactLiteral(n);v.varying=v.number==null;return v;
        }
        if(n.tag().equals("postfix") || (n.tag().equals("unary")&&Set.of("++","--").contains(n.value()))){
            Node place=n.children().getFirst();
            if(place.tag().equals("name"))current.locals.put(place.value(),unknown("mutation"));
            else invalidate();
            return unknown("mutation-result");
        }
        if(n.tag().equals("binary")&&Set.of("+","-","*").contains(n.value())){
            Value a=expression(n.children().getFirst()),b=expression(n.children().getLast());
            Value v=add(n.value());use(v,a);use(v,b);expressions.put(n,v);return v;
        }
        // Short-circuiting may skip mutations. A mutation can only kill a fact here.
        List<Value> args=new ArrayList<>();
        for(Node c:n.children())args.add(expression(c));
        Value v=unknown(n.tag());
        for(Value arg:args)use(v,arg);
        return v;
    }
    private void statement(Node n){
        if(current==null)return;
        tick();
        List<Node> c=n.children();
        switch(n.tag()){
            case "program","block" -> {for(Node child:c)statement(child);}
            case "class","const","func","empty" -> {}
            case "expression" -> expression(c.getFirst());
            case "assign" -> {
                Node l=c.getFirst();
                if(!l.tag().equals("name")){invalidate();return;}
                Value v=expression(c.getLast());
                current.locals.put(l.value(),n.value().equals("=")?v:unknown("compound"));
            }
            case "if" -> {
                use(unknown("branch"),expression(c.getFirst()));
                Block yes=block(),no=block(),join=block();
                edge(yes);edge(no);
                current=yes;statement(c.get(1));edge(join);
                current=no;if(c.size()==3)statement(c.get(2));edge(join);
                current=join;
            }
            case "for","while","foreach" -> {
                boolean counted=n.tag().equals("for"),each=n.tag().equals("foreach");
                if(counted)statement(c.getFirst());
                if(each)expression(c.getFirst());
                Block test=block(),body=block(),step=block(),end=block();
                edge(test);current=test;
                if(!each)use(unknown("branch"),expression(c.get(counted?1:0)));
                else current.locals.put(n.value(),unknown("element"));
                edge(body);edge(end);
                loops.push(new Loop(end,step));current=body;statement(c.getLast());loops.pop();
                edge(step);current=step;if(counted)statement(c.get(2));edge(test);current=end;
            }
            case "continue","break" -> {
                edge(n.tag().equals("break")?loops.peek().exit:loops.peek().next);current=null;
            }
            case "return","throw" -> {
                if(!c.isEmpty())use(unknown(n.tag()),expression(c.getFirst()));
                current=null;
            }
            default -> invalidate();
        }
    }
    private void solve(){
        Deque<Value> work=new ArrayDeque<>(values);
        while(!work.isEmpty()){
            tick();
            Value v=work.removeFirst();
            if(v.varying || v.op.equals("literal"))continue;
            Long old=v.number;
            if(v.op.equals("phi")){
                for(Value a:v.inputs){
                    tick();
                    if(a.varying || (v.number!=null&&a.number!=null&&!v.number.equals(a.number))){
                        v.varying=true;break;
                    }
                    if(a.number!=null)v.number=a.number;
                }
            }else{
                Value a=v.inputs.getFirst(),b=v.inputs.getLast();
                if(a.varying||b.varying)v.varying=true;
                else if(a.number!=null&&b.number!=null)try{
                    long x=switch(v.op){
                        case "+"->Math.addExact(a.number,b.number);
                        case "-"->Math.subtractExact(a.number,b.number);
                        default->Math.multiplyExact(a.number,b.number);
                    };
                    if(x<0||x>=(1L<<62))v.varying=true;
                    else v.number=x;
                }catch(ArithmeticException overflow){v.varying=true;}
            }
            if(v.varying||!Objects.equals(old,v.number)){
                for(Value user:v.users){tick();work.addLast(user);}
            }
        }
    }
    private Node rewrite(Node n){
        tick();
        Value v=expressions.get(n);
        if(v!=null&&!v.varying&&v.number!=null){
            replacements++;return new Node("number",v.number.toString(),n.at(),List.of());
        }
        if(n.children().isEmpty()||n.tag().equals("class"))return n;
        List<Node> children=new ArrayList<>();
        for(Node child:n.children())children.add(rewrite(child));
        return new Node(n.tag(),n.value(),n.at(),children);
    }
    private void procedure(Node body){
        names.clear();collect(body);current=block();
        for(Value input:current.params.values())input.varying=true;
        statement(body);
    }
    Node optimize(Node program){
        try{
            procedure(program);
            for(Node n:program.children())if(n.tag().equals("func"))procedure(n.children().getLast());
            solve();
            Node result=rewrite(program);
            return replacements==0?program:result;
        }catch(Limit exhausted){replacements=0;return program;}
    }
    String stats(){return "blocks="+blocks.size()+", SSA values="+values.size()+", propagated="+replacements;}
}
