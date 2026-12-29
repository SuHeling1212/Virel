import java.util.*;

/** Whole-function interference coloring. Frame homes remain valid at safepoints.
 * Loop-carried values cover the entire outer loop, including all side exits.
 * With handlers we reserve distinct homes for every promoted name,
 * so return and unwind edges can reload without a runtime live-range map. */
final class HotLocal {
    private static final class Range {
        int score;
        boolean test;
    }
    private final Map<String,Range> ranges=new LinkedHashMap<>();
    private final RuntimeArm64 backend;
    private boolean calls;
    HotLocal(RuntimeArm64 backend){this.backend=backend;}
    private Range range(String key){return ranges.computeIfAbsent(key,k->new Range());}
    Map<String,Integer> pick(Node body,List<Node> params,List<RuntimeArm64.Ty> args){
        calls=args.stream().anyMatch(t->t!=RuntimeArm64.Ty.INT&&t!=RuntimeArm64.Ty.BOOL);
        for(Node p:params)range(p.value());
        if(!walk(body,1))return Map.of();
        Map<String,Integer> result=new LinkedHashMap<>();
        LiveGraph graph=new LiveGraph(backend,ranges.keySet());
        graph.solve(body,params);
        List<List<String>> colors=new ArrayList<>();
        for(var entry:ranges.entrySet().stream()
                .sorted(Comparator.comparingInt(e->-e.getValue().score)).toList()){
            Range r=entry.getValue();
            if(r.score<=2||backend.consts.containsKey(entry.getKey()))continue;
            if(!r.test&&r.score<5)continue;
            if(calls&&!r.test)continue;
            int color=0;
            while(color<colors.size()&&colors.get(color).stream().anyMatch(key->graph.clash(key,entry.getKey())))color++;
            if(color>=8)continue; // spill to the authoritative frame home
            if(color==colors.size())colors.add(new ArrayList<>());
            colors.get(color).add(entry.getKey());
            result.put(entry.getKey(),18+color);
        }
        return result;
    }
    // Include operands of nested scalar predicates in the same global
    // coloring as direct loop bounds. Never descend into calls or indices.
    private void predicate(Node n){
        if(n.tag().equals("name"))range(n.value()).test=true;
        else if(n.tag().equals("binary")&&backend.optStep())
            for(Node child:n.children())predicate(child);
    }
    private boolean walk(Node n,int weight){
        if(!backend.optStep())return false;
        boolean loop=Set.of("while","for","foreach").contains(n.tag());
        if(loop){
            weight=Math.min(1000,weight*10);
            Node condition=n.children().get(n.tag().equals("for")?1:0);
            if(condition.tag().equals("binary"))
                predicate(condition);
        }
        switch(n.tag()){
            case "number","boolean","if","block","while","for","return","expression","continue","break","empty","unary","postfix"->{}
            case "binary"->{if(n.value().equals("%"))calls=true;}
            default->calls=true;
            case "name"->{
                range(n.value()).score+=weight;
            }
            case "assign"->{
                Node lhs=n.children().getFirst();
                if(lhs.tag().equals("name"))range(lhs.value()).score-=2*weight;
            }
        }
        for(Node c:n.children())if(!walk(c,weight))return false;
        return true;
    }
}
