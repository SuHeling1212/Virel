import java.util.*;

/** One platform scratch register, allocated across the CFG of a leaf unit.
 * Reject calls, exceptions and indirect mutations. Preserve stack GC roots. */
final class HotLocal {
    private final Map<String,Integer> benefit=new LinkedHashMap<>();
    private final RuntimeArm64 backend;
    HotLocal(RuntimeArm64 backend){this.backend=backend;}
    String pick(Node body){
        if(!walk(body,1))return null;
        String best=null;
        int score=2;
        for(var e:benefit.entrySet())if(e.getValue()>score){
            best=e.getKey();score=e.getValue();
        }
        return best;
    }
    boolean walk(Node n,int weight){
        if(!backend.optStep())return false;
        switch(n.tag()){
            case "while","for"->weight=Math.min(1000,weight*10);
            case "assign"->{
                Node left=n.children().getFirst();
                if(!left.tag().equals("name"))return false;
                benefit.merge(left.value(),-weight,Integer::sum);
                return walk(n.children().get(1),weight);
            }
            case "name"->benefit.merge(n.value(),weight,Integer::sum);
            case "number","block","boolean","if","binary","return","expression","continue","break","empty","unary","postfix"->{}
            default->{return false;}
        }
        for(Node c:n.children())if(!walk(c,weight))return false;
        return true;
    }
}
