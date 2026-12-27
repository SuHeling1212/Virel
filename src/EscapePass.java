import java.util.*;

/** Scalar replacement of method-local, unaliased data records. */
final class EscapePass {
    private final RuntimeArm64 backend;
    private record Candidate(Node creation, RuntimeArm64.Klass type, String prefix,Map<String,Node> fields){}
    private static final class Limit extends RuntimeException {}
    private final Map<String,Candidate> records=new LinkedHashMap<>();
    private int serial;
    int replaced;
    EscapePass(RuntimeArm64 backend){this.backend=backend;}
    private void tick(){if(!backend.optStep())throw new Limit();}
    private boolean eligible(RuntimeArm64.Klass k){
        if(k==null||k.base!=null||k.fields.isEmpty()||k.fields.size()>12)return false;
        for(var f:k.fields.values()){
            tick();
            if(backend.compactLiteral(f.initial())==null)return false;
        }
        return true;
    }
    // Inline only constructors composed entirely of this.field = parameter
    // or literal. Never erase an effectful initializer or argument.
    private Map<String,Node> initializers(RuntimeArm64.Klass k,Node creation,String target){
        Map<String,Node> init=new LinkedHashMap<>();
        for(var f:k.fields.values())init.put(f.name(),f.initial());
        int n=creation.children().size();
        var ctor=k.methods.get("init/"+n);
        if(ctor==null)return n==0?init:null;
        Map<String,Node> args=new HashMap<>();
        for(int i=0;i<n;i++){
            Node arg=creation.children().get(i);
            if(backend.compactLiteral(arg)==null&&(!arg.tag().equals("name")||arg.value().equals(target)))return null;
            args.put(ctor.function().params().get(i+1).value(),arg);
        }
        for(Node stmt:ctor.function().node().children().getLast().children()){
            tick();
            if(!stmt.tag().equals("assign")||!"=".equals(stmt.value()))return null;
            Node l=stmt.children().getFirst(),r=stmt.children().getLast();
            if(!l.tag().equals("member")||!init.containsKey(l.value())||
               !l.children().getFirst().tag().equals("name")||!"this".equals(l.children().getFirst().value()))return null;
            Node source=r.tag().equals("name")?args.get(r.value()):backend.compactLiteral(r)!=null?r:null;
            if(source==null)return null;
            init.put(l.value(),source);
        }
        return init;
    }
    private void discover(Node block){
        records.clear();
        Set<String> rejected=new HashSet<>();
        for(Node n:block.children()){
            tick();
            if(!n.tag().equals("assign")||!n.value().equals("="))continue;
            Node l=n.children().getFirst(),r=n.children().getLast();
            if(!l.tag().equals("name")||!r.tag().equals("new"))continue;
            var k=backend.classes.get(r.value());
            if(!eligible(k))continue;
            var fields=initializers(k,r,l.value());
            if(fields==null)continue;
            if(records.put(l.value(),new Candidate(n,k,"$scalar"+serial+++"$",fields))!=null)rejected.add(l.value());
        }
        for(String name:rejected)records.remove(name);
    }
    private Candidate field(Node n){
        if(!n.tag().equals("member")||!n.children().getFirst().tag().equals("name"))return null;
        Candidate c=records.get(n.children().getFirst().value());
        return c!=null&&c.type.fields.containsKey(n.value())?c:null;
    }
    private void inspect(Node n){
        tick();
        if(n.tag().equals("class")||n.tag().equals("func"))return;
        if(n.tag().equals("name")||n.tag().equals("foreach")||n.tag().equals("try"))records.remove(n.value());
        if(field(n)!=null)return;
        if(n.tag().equals("assign")){
            Candidate c=records.get(n.children().getFirst().value());
            if(c!=null&&n==c.creation)return;
        }
        for(Node child:n.children())inspect(child);
    }
    private Node local(Node n,Candidate c,String key){
        return new Node("name",c.prefix+key,n.at(),List.of());
    }
    private Node replace(Node n){
        tick();
        if(n.tag().equals("class")||n.tag().equals("func"))return n;
        Candidate member=field(n);
        if(member!=null)return local(n,member,n.value());
        if(n.tag().equals("assign")){
            Candidate c=records.get(n.children().getFirst().value());
            if(c!=null&&n==c.creation){
                List<Node> init=new ArrayList<>();
                for(var f:c.type.fields.values()){
                    tick();
                    init.add(new Node("assign","=",n.at(),List.of(local(n,c,f.name()),c.fields.get(f.name()))));
                }
                replaced++;
                return new Node("block","",n.at(),init);
            }
        }
        if(n.children().isEmpty())return n;
        return new Node(n.tag(),n.value(),n.at(),n.children().stream().map(this::replace).toList());
    }
    private Node procedure(Node body,List<Node> params){
        discover(body);
        for(Node param:params)records.remove(param.value());
        if(records.isEmpty())return body;
        inspect(body);
        return records.isEmpty()?body:replace(body);
    }
    Node optimize(Node program){
        try{
            Node top=procedure(program,List.of());
            List<Node> all=new ArrayList<>();
            for(Node n:top.children()){
                tick();
                if(n.tag().equals("func")){
                    var children=new ArrayList<>(n.children());
                    Node body=children.removeLast();
                    children.add(procedure(body,children));
                    n=new Node(n.tag(),n.value(),n.at(),children);
                }
                all.add(n);
            }
            return replaced==0?program:new Node(program.tag(),program.value(),program.at(),all);
        }catch(Limit exhausted){replaced=0;return program;}
    }
}
