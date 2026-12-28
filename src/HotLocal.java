import java.util.*;

/** Whole-function interval allocation. Frame homes remain valid at safepoints.
 * Loop-carried values cover the entire outer loop, including all side exits.
 * With handlers we reserve distinct homes for every promoted name,
 * so return and unwind edges can reload without a runtime live-range map. */
final class HotLocal {
    private static final class Range {
        int start=Integer.MAX_VALUE,end,score;
        boolean test;
        void touch(int pos,int weight){
            start=Math.min(start,pos);end=Math.max(end,pos);score+=weight;
        }
        boolean overlaps(Range r){return start<=r.end&&r.start<=end;}
    }
    private final Map<String,Range> ranges=new LinkedHashMap<>();
    private final RuntimeArm64 backend;
    private int pos;
    private boolean calls,handlers;
    HotLocal(RuntimeArm64 backend){this.backend=backend;}
    private Range range(String key){return ranges.computeIfAbsent(key,k->new Range());}
    Map<String,Integer> pick(Node body,List<Node> params,List<RuntimeArm64.Ty> args){
        calls=args.stream().anyMatch(t->t!=RuntimeArm64.Ty.INT&&t!=RuntimeArm64.Ty.BOOL);
        for(Node p:params)range(p.value()).touch(0,0);
        if(!walk(body,1,null))return Map.of();
        Map<String,Integer> result=new LinkedHashMap<>();
        List<List<Range>> colors=new ArrayList<>();
        for(var entry:ranges.entrySet().stream()
                .sorted(Comparator.comparingInt(e->-e.getValue().score)).toList()){
            Range r=entry.getValue();
            if(r.score<=2||backend.consts.containsKey(entry.getKey()))continue;
            if(!r.test&&r.score<25)continue;
            if(calls&&!r.test)continue;
            int color=0;
            while(color<colors.size()&&(handlers||colors.get(color).stream().anyMatch(r::overlaps)))color++;
            if(color>=8)continue; // spill to the authoritative frame home
            if(color==colors.size())colors.add(new ArrayList<>());
            colors.get(color).add(r);
            result.put(entry.getKey(),18+color);
        }
        return result;
    }
    private boolean walk(Node n,int weight,Set<String> outer){
        if(!backend.optStep())return false;
        int begin=++pos;
        if(n.tag().equals("try"))handlers=true;
        boolean loop=Set.of("while","for","foreach").contains(n.tag());
        Set<String> live=loop&&outer==null?new LinkedHashSet<>():outer;
        if(loop){
            weight=Math.min(1000,weight*10);
            Node condition=n.children().get(n.tag().equals("for")?1:0);
            if(condition.tag().equals("binary"))
                for(Node c:condition.children())if(c.tag().equals("name"))range(c.value()).test=true;
        }
        switch(n.tag()){
            case "number","boolean","if","block","while","for","return","expression","continue","break","empty","unary","postfix"->{}
            case "binary"->{if(n.value().equals("%"))calls=true;}
            default->calls=true;
            case "name"->{
                range(n.value()).touch(pos,weight);
                if(live!=null)live.add(n.value());
            }
            case "assign"->{
                Node lhs=n.children().getFirst();
                if(lhs.tag().equals("name"))range(lhs.value()).score-=2*weight;
            }
        }
        for(Node c:n.children())if(!walk(c,weight,live))return false;
        if(loop&&outer==null)for(String key:live){
            Range r=range(key);r.touch(begin,0);r.touch(pos,0);
        }
        return true;
    }
}
