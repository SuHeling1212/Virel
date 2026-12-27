import java.util.*;

/** Bounded one-level inlining on the already type-checked tree. Only
 * repeatable operands can be substituted without changing evaluation order. */
final class InlinePass {
    private final RuntimeArm64 a;
    private static final class Budget extends RuntimeException {}
    int count;
    InlinePass(RuntimeArm64 a){this.a=a;}
    private void tick(){if(!a.optStep())throw new Budget();}
    Node optimize(Node program){
        try{return visit(program);}catch(Budget e){count=0;return program;}
    }
    private Node visit(Node n){
        tick();
        if(n.tag().equals("call")&&n.children().getFirst().tag().equals("name")){
            Node replacement=inline(n);
            if(replacement!=null){count++;return replacement;}
        }
        if(n.children().isEmpty())return n;
        var out=new ArrayList<Node>();
        boolean changed=false;
        for(Node c:n.children()){
            Node next=visit(c);out.add(next);changed|=next!=c;
        }
        return changed?new Node(n.tag(),n.value(),n.at(),out):n;
    }
    private Node inline(Node call){
        var args=call.children();
        String key=args.getFirst().value()+"/"+(args.size()-1);
        var f=a.functions.get(key);
        if(f==null||f.owner()!=null||args.size()>5)return null;
        Node block=f.node().children().getLast();
        if(block.children().size()!=1)return null;
        Node ret=block.children().getFirst();
        if(!ret.tag().equals("return")||ret.children().size()!=1)return null;
        var bindings=new HashMap<String,Node>();
        for(int i=1;i<args.size();i++){
            Node arg=args.get(i);
            if(!arg.tag().equals("name")&&a.compactLiteral(arg)==null)return null;
            bindings.put(f.params().get(i-1).value(),arg);
        }
        return substitute(ret.children().getFirst(),bindings,3);
    }
    private Node substitute(Node n,Map<String,Node> bindings,int depth){
        tick();
        if(n.tag().equals("name"))return bindings.get(n.value());
        if(a.compactLiteral(n)!=null)return n;
        if(depth==0||!n.tag().equals("binary")||!Set.of("+","-","*","%","<",">","==","!=").contains(n.value()))return null;
        Node l=substitute(n.children().getFirst(),bindings,depth-1);
        Node r=substitute(n.children().getLast(),bindings,depth-1);
        return l==null||r==null?null:new Node("binary",n.value(),n.at(),List.of(l,r));
    }
}
