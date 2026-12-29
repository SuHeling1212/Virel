import java.util.*;

/** Closed scalar control flow. The backend accepts only a fully constant
 * LLVM result, checked against a separately evaluated exact execution. */
final class LlvmRegion {
    private static final class Skip extends RuntimeException {}
    private static void need(boolean b){if(!b)throw new Skip();}
    private final RuntimeArm64 a;
    private final Map<String,Node> locals=new LinkedHashMap<>();
    private final Map<String,Long> initial=new LinkedHashMap<>();
    private final Map<String,Long> state=new HashMap<>();
    private final StringBuilder ir=new StringBuilder();
    private final Node root;
    private int serial,steps;
    private String tuple;
    private LlvmRegion(RuntimeArm64 a,Node root){this.a=a;this.root=root;}
    private static Node left(Node n){return n.children().getFirst();}
    private static Node right(Node n){return n.children().getLast();}
    private void tick(){need(++steps<=32000&&a.optStep());}
    static LlvmRegion tryBuild(RuntimeArm64 a,List<Node> body,int pos,int id){
        Node root=body.get(pos);
        if(!Set.of("while","if").contains(root.tag()))return null;
        LlvmRegion r=new LlvmRegion(a,root);
        try{
            for(int i=pos-1;i>=0&&r.locals.size()<8;i--){
                Node n=body.get(i);
                if(!n.tag().equals("assign")||!n.value().equals("=")||!left(n).tag().equals("name"))break;
                Long value=a.compactLiteral(right(n));
                if(value==null)break;
                String name=left(n).value();
                r.locals.putIfAbsent(name,left(n));
                r.initial.putIfAbsent(name,value);
            }
            need(!r.locals.isEmpty());
            r.build(id);
            r.state.putAll(r.initial);
            r.run(root);
            return r;
        }catch(Skip|ArithmeticException e){return null;}
    }
    private String slot(Node n){
        need(n.tag().equals("name")&&locals.containsKey(n.value()));
        return "%s"+new ArrayList<>(locals.keySet()).indexOf(n.value());
    }
    private void line(String s){ir.append(s).append('\n');}
    private String value(String op){
        String v="%v"+serial++;
        line(v+" = "+op);return v;
    }
    private String emit(Node n){
        tick();
        Long c=a.compactLiteral(n);
        if(c!=null)return c.toString();
        if(n.tag().equals("name"))return value("load i128, ptr "+slot(n));
        need(n.tag().equals("binary"));
        String op=switch(n.value()){
            case "+"->"add";case "-"->"sub";case "*"->"mul";case "%"->"urem";default->throw new Skip();
        };
        return value(op+" i128 "+emit(left(n))+", "+emit(right(n)));
    }
    private void statement(Node n){
        tick();
        switch(n.tag()){
            case "block"->n.children().forEach(this::statement);
            case "assign"->{
                need(n.value().equals("="));
                line("store i128 "+emit(right(n))+", ptr "+slot(left(n)));
            }
            case "expression"->{
                Node x=left(n);
                need(x.tag().equals("postfix")&&Set.of("++","--").contains(x.value()));
                line("store i128 "+value((x.value().equals("++")?"add":"sub")+" i128 "+emit(left(x))+", 1")+", ptr "+slot(left(x)));
            }
            case "while","if"->{
                boolean loop=n.tag().equals("while");
                need(!loop||n==root);
                Node cond=left(n);
                need(cond.tag().equals("binary"));
                String op=switch(cond.value()){
                    case "<"->"slt";case "<="->"sle";case ">"->"sgt";case ">="->"sge";
                    case "=="->"eq";case "!="->"ne";default->throw new Skip();
                };
                int id=serial++;
                line("br label %check"+id);
                line("check"+id+":");
                String pred=value("icmp "+op+" i128 "+emit(left(cond))+", "+emit(right(cond)));
                line("br i1 "+pred+", label %yes"+id+", label %no"+id);
                line("yes"+id+":");statement(n.children().get(1));
                line("br label %"+(loop?"check":"end")+id);
                line("no"+id+":");
                if(!loop){
                    if(n.children().size()==3)statement(right(n));
                    line("br label %end"+id);line("end"+id+":");
                }
            }
            default->throw new Skip();
        }
    }
    private void build(int id){
        tuple="{ "+String.join(", ",Collections.nCopies(locals.size(),"i128"))+" }";
        line("define "+tuple+" @region"+id+"() {");
        for(Node n:locals.values()){
            line(slot(n)+" = alloca i128");
            line("store i128 "+initial.get(n.value())+", ptr "+slot(n));
        }
        statement(root);
        String result="poison";int i=0;
        for(Node n:locals.values())
            result=value("insertvalue "+tuple+" "+result+", i128 "+emit(n)+", "+i++);
        line("ret "+tuple+" "+result);line("}");
    }
    String ir(){return ir.toString();}
    private long compact(long x){need(x>=0&&x<(1L<<62));return x;}
    private long eval(Node n){
        tick();
        if(n.tag().equals("name"))return state.get(n.value());
        if(n.tag().equals("number"))return a.compactLiteral(n);
        long x=eval(left(n)),y=eval(right(n));
        return compact(switch(n.value()){
            case "+"->Math.addExact(x,y);case "-"->Math.subtractExact(x,y);
            case "*"->Math.multiplyExact(x,y);case "%"->x%y;default->throw new Skip();
        });
    }
    private boolean test(Node n){
        long x=eval(left(n)),y=eval(right(n));
        return switch(n.value()){
            case "<"->x<y;case "<="->x<=y;case ">"->x>y;case ">="->x>=y;
            case "=="->x==y;case "!="->x!=y;default->throw new Skip();
        };
    }
    private void run(Node n){
        tick();
        switch(n.tag()){
            case "block"->n.children().forEach(this::run);
            case "assign"->state.put(left(n).value(),eval(right(n)));
            case "expression"->{String k=left(left(n)).value();state.put(k,compact(state.get(k)+(left(n).value().equals("++")?1:-1)));}
            case "while"->{while(test(left(n)))run(right(n));}
            case "if"->{if(test(left(n)))run(n.children().get(1));else if(n.children().size()==3)run(right(n));}
            default->throw new Skip();
        }
    }
    void accept(String output,int id,Map<Node,Node> accepted){
        int start=output.indexOf("@region"+id+"()");
        if(start<0)return;
        int end=output.indexOf("\n}",start);
        if(end<0)return;
        StringJoiner expected=new StringJoiner(", ","ret "+tuple+" { "," }");
        List<Node> stores=new ArrayList<>();
        for(var entry:locals.entrySet()){
            long x=state.get(entry.getKey());
            expected.add("i128 "+x);
            if(x==initial.get(entry.getKey()))continue;
            Node literal=new Node("number",Long.toString(x),root.at(),List.of());
            stores.add(new Node("assign","=",root.at(),List.of(entry.getValue(),literal)));
        }
        if(output.substring(start,end).lines().anyMatch(line->line.strip().equals(expected.toString())))
            accepted.put(root,new Node("block","",root.at(),stores));
    }
}
