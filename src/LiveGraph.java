import java.util.*;

/** Backwards data flow on statement edges. Every use within an expression
 * conflicts with every other use, including both short-circuit operands.
 * The interference graph includes dead stores since codegen still emits them. */
final class LiveGraph {
    private static final class Block {
        final BitSet use=new BitSet(),in=new BitSet();
        final List<Block> succ=new ArrayList<>(),pred=new ArrayList<>();
        int def=-1;
        void edge(Block target){
            if(target!=null){succ.add(target);target.pred.add(this);}
        }
    }
    private final List<Block> blocks=new ArrayList<>();
    private final Map<String,Integer> ids=new LinkedHashMap<>();
    private final BitSet[] conflicts;
    private final RuntimeArm64 rt;
    private boolean conservative;
    LiveGraph(RuntimeArm64 rt,Collection<String> names){
        this.rt=rt;
        for(String name:names)ids.put(name,ids.size());
        conflicts=new BitSet[ids.size()];
        Arrays.setAll(conflicts,i->new BitSet());
    }
    boolean clash(String a,String b){return conservative||conflicts[ids.get(a)].get(ids.get(b));}
    private void reads(Node n,Block b){
        if(n.tag().equals("name")&&ids.containsKey(n.value()))b.use.set(ids.get(n.value()));
        for(Node c:n.children())reads(c,b);
    }
    private Block block(){
        Block b=new Block();blocks.add(b);return b;
    }
    private Block build(Node n,Block next,Block exit,Block step){
        List<Node> c=n.children();
        if(n.tag().equals("block")){
            for(int i=c.size()-1;i>=0;i--)next=build(c.get(i),next,exit,step);
            return next;
        }
        Block b=block();
        switch(n.tag()){
            case "if"->{
                reads(c.get(0),b);
                b.edge(build(c.get(1),next,exit,step));
                b.edge(c.size()==3?build(c.get(2),next,exit,step):next);
            }
            case "while"->{
                reads(c.get(0),b);b.edge(next);b.edge(build(c.get(1),b,next,b));
            }
            case "for"->{
                Block update=build(c.get(2),b,next,b);
                reads(c.get(1),b);b.edge(next);b.edge(build(c.get(3),update,next,update));
                return build(c.get(0),b,exit,step);
            }
            case "break"->b.edge(exit);
            case "continue"->b.edge(step);
            case "return","throw"->reads(n,b);
            case "try","foreach"->conservative=true;
            case "assign"->{
                if(c.get(0).tag().equals("name")&&n.value().equals("=")){
                    b.def=ids.getOrDefault(c.get(0).value(),-1);
                    reads(c.get(1),b);
                }else reads(n,b);
                b.edge(next);
            }
            default->{reads(n,b);b.edge(next);}
        }
        return b;
    }
    void solve(Node body,List<Node> params){
        Block first=build(body,null,null,null);
        if(conservative)return;
        for(Node p:params.reversed()){
            Block b=block();b.def=ids.get(p.value());b.edge(first);first=b;
        }
        ArrayDeque<Block> queue=new ArrayDeque<>(blocks);
        while(!queue.isEmpty()){
            if(!rt.optStep()){conservative=true;return;}
            Block b=queue.removeFirst();
            BitSet live=new BitSet();
            for(Block s:b.succ)live.or(s.in);
            if(b.def>=0){
                live.clear(b.def);
                conflicts[b.def].or(live);
                for(int i=live.nextSetBit(0);i>=0;i=live.nextSetBit(i+1))conflicts[i].set(b.def);
            }
            live.or(b.use);
            if(!live.equals(b.in)){b.in.or(live);queue.addAll(b.pred);}
        }
    }
}
