import java.util.*;

/** Optional O3 straight-line specialization. The original tree is checked first. */
final class ScalarPass {
    private final RuntimeArm64 backend;
    private final Map<String,Node> functions=new HashMap<>();
    private final Map<String,Long> values=new HashMap<>();
    private final Map<String,Integer> stores=new HashMap<>();
    private final List<Node> output=new ArrayList<>();
    private static final class Limit extends RuntimeException {}
    int removed, propagated, calls, scalars;

    ScalarPass(RuntimeArm64 backend){this.backend=backend;}
    private void tick(){if(!backend.optStep())throw new Limit();}
    private Node first(Node n){return n.children().getFirst();}
    private Node literal(Node n,long value){
        return new Node("number",Long.toString(value),n.at(),List.of());
    }
    // Only evaluate expressions whose entire computation fits the immediate representation.
    private Long eval(Node n,Map<String,Long> env,int depth){
        tick();
        if(depth>48)return null;
        // A freshly created receiver consumed solely by a field read cannot escape.
        // Require all initializers to be compact literals, including unread fields.
        if(n.tag().equals("member") && first(n).tag().equals("new") && first(n).children().isEmpty()){
            var k=backend.classes.get(first(n).value());
            if(k==null || k.base!=null || k.methods.containsKey("init/0"))return null;
            Long value=null;
            for(var field:k.fields.values()){
                tick();
                Long v=backend.compactLiteral(field.initial());
                if(v==null)return null;
                if(field.name().equals(n.value()))value=v;
            }
            if(value!=null)scalars++;
            return value;
        }
        if(n.tag().equals("number"))return backend.compactLiteral(n);
        if(n.tag().equals("name"))return env.get(n.value());
        if(n.tag().equals("binary")&&Set.of("+","-","*").contains(n.value())){
            Long a=eval(first(n),env,depth+1);
            if(a==null)return null;
            Long b=eval(n.children().get(1),env,depth+1);
            if(b==null)return null;
            try{
                long result=switch(n.value()){
                    case "+" -> Math.addExact(a,b);
                    case "-" -> Math.subtractExact(a,b);
                    default -> Math.multiplyExact(a,b);
                };
                if(result>=0 && result<(1L<<62))return result;
            } catch(ArithmeticException overflow){return null;}
        }
        if(n.tag().equals("call")&&env==values&&first(n).tag().equals("name")){
            Node fn=functions.get(first(n).value()+"/"+(n.children().size()-1));
            if(fn==null)return null;
            Map<String,Long> args=new HashMap<>();
            for(int i=1;i<n.children().size();i++){
                Long arg=eval(n.children().get(i),env,depth+1);
                if(arg==null)return null;
                args.put(fn.children().get(i-1).value(),arg);
            }
            Long result=eval(first(first(fn.children().getLast())),args,depth+1);
            if(result!=null)calls++;
            return result;
        }
        return null;
    }
    private void barrier(){values.clear();stores.clear();}
    private void statement(Node n){
        tick();
        if(n.tag().equals("assign") && n.value().equals("=") && first(n).tag().equals("name")){
            Node rhs=n.children().get(1);
            Long v=eval(rhs,values,0);
            if(v!=null){
                String name=first(n).value();
                Integer old=stores.put(name,output.size());
                if(old!=null){output.set(old,null);removed++;}
                values.put(name,v);
                if(!rhs.tag().equals("number"))propagated++;
                output.add(new Node("assign","=",n.at(),List.of(first(n),literal(rhs,v))));
                return;
            }
        }
        if(n.tag().equals("expression")&&first(n).tag().equals("call")){
            Node call=first(n);
            if(Set.of("io.print","io.println").contains(backend.a.path(first(call)))&&call.children().size()==2){
                Node arg=call.children().get(1);
                Long v=eval(arg,values,0);
                if(v!=null){
                    if(!arg.tag().equals("number"))propagated++;
                    Node next=new Node("call",call.value(),call.at(),List.of(first(call),literal(arg,v)));
                    output.add(new Node("expression",n.value(),n.at(),List.of(next)));
                    return;
                }
            }
        }
        // Never remove a store across an unknown read, branch, mutation or external operation.
        barrier();
        output.add(n);
    }
    Node optimize(Node program){
        try {
            for(Node fn:program.children()){
                tick();
                if(!fn.tag().equals("func"))continue;
                Node body=fn.children().getLast();
                if(body.children().size()==1 && first(body).tag().equals("return")
                        && first(body).children().size()==1)
                    functions.put(fn.value()+"/"+(fn.children().size()-1),fn);
            }
            for(Node n:program.children())statement(n);
            for(int i:stores.values()){output.set(i,null);removed++;}
            if(removed+propagated==0)return program;
            output.removeIf(Objects::isNull);
            return new Node(program.tag(),program.value(),program.at(),output);
        }catch(Limit exhausted){return program;}
    }
}
