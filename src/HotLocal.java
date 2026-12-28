import java.util.*;

/** Up to four registers, allocated across the CFG of a function.
 * Reject indirect calls, exceptions and indirect mutations. Preserve stack GC roots. */
final class HotLocal {
    private final Map<String,Integer> benefit=new LinkedHashMap<>();
    private final RuntimeArm64 backend;
    HotLocal(RuntimeArm64 backend){this.backend=backend;}
    private boolean calls;
    private final Set<String> tests=new LinkedHashSet<>();
    Map<String,Integer> pick(Node body){
        if(!walk(body,1))return Map.of();
        if(calls&&tests.isEmpty())return Map.of();
        Map<String,Integer> regs=new LinkedHashMap<>();
        benefit.entrySet().stream().filter(e->e.getValue()>2&&(!calls||tests.contains(e.getKey())))
            .sorted(Map.Entry.<String,Integer>comparingByValue().reversed())
            .forEach(e->{
                if(regs.isEmpty()||regs.size()<4&&tests.contains(e.getKey()))
                    regs.put(e.getKey(),18+regs.size());
            });
        return regs;
    }
    boolean walk(Node n,int weight){
        if(!backend.optStep())return false;
        switch(n.tag()){
            case "while","for"->{
                weight=Math.min(1000,weight*10);
                Node test=n.children().get(n.tag().equals("while")?0:1);
                if(test.tag().equals("binary")&&Set.of("<","<=",">",">=").contains(test.value()))
                    for(Node x:test.children())if(x.tag().equals("name"))tests.add(x.value());
            }
            case "call"->{
                Node callee=n.children().getFirst();
                if(!callee.tag().equals("name")||
                   !backend.functions.containsKey(callee.value()+"/"+(n.children().size()-1)))return false;
                calls=true;
                for(int i=1;i<n.children().size();i++)if(!walk(n.children().get(i),weight))return false;
                return true;
            }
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
