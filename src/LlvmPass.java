import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** LLVM is an untrusted source of optimization candidates, never a code generator.
 * Export pure arithmetic only. Confirm the imported polynomial over Z, independently
 * of LLVM's modular width. No names or paths from the user's source enter the IR.
 */
final class LlvmPass {
    private final RuntimeArm64 a;
    private final List<Unit> batch = new ArrayList<>();
    private final Map<Node,Node> accepted = new IdentityHashMap<>();
    private static final class Unsupported extends RuntimeException {}
    private record Term(String id, Map<String,BigInteger> poly, Node node, int cost) {}
    private static void require(boolean ok){if(!ok)throw new Unsupported();}
    LlvmPass(RuntimeArm64 a){this.a=a;}

    private static Term literal(String value,Tok at) {
        BigInteger n=new BigInteger(value);
        require(n.signum()>=0 && n.bitLength()<=62);
        return new Term(value,n.signum()==0?Map.of():Map.of("",n),
            new Node("number",value,at,List.of()),0);
    }
    private static Term combine(String op,Term l,Term r,String id,Tok at){
        int cost=l.cost+r.cost+1;
        require(cost<=16);
        var p=new HashMap<String,BigInteger>();
        if(op.equals("*")){
            for(var x:l.poly.entrySet())for(var y:r.poly.entrySet()){
                char[] key=(x.getKey()+y.getKey()).toCharArray();
                Arrays.sort(key);
                p.merge(new String(key),x.getValue().multiply(y.getValue()),BigInteger::add);
            }
        }else{
            p.putAll(l.poly);
            r.poly.forEach((k,v)->p.merge(k,op.equals("+")?v:v.negate(),BigInteger::add));
        }
        p.values().removeIf(BigInteger.ZERO::equals);
        require(p.size()<=64);
        return new Term(id,p,new Node("binary",op,at,List.of(l.node,r.node)),cost);
    }
    private final class Unit {
        final Node root;
        final Map<String,Term> inputs=new LinkedHashMap<>();
        final StringBuilder code=new StringBuilder();
        final Term source;
        int serial;
        Unit(Node root){this.root=root;source=export(root,0);}
        Term export(Node n,int depth){
            require(depth<=8 && a.optStep());
            Long number=a.compactLiteral(n);
            if(number!=null)return literal(number.toString(),n.at());
            if(n.tag().equals("name")){
                require(!a.consts.containsKey(n.value()) && inputs.size()<16);
                return inputs.computeIfAbsent(n.value(),k->new Term("%x"+inputs.size(),
                    Map.of(String.valueOf((char)('a'+inputs.size())),BigInteger.ONE),n,0));
            }
            require(n.tag().equals("binary"));
            String op=switch(n.value()){case "+"->"add";case "-"->"sub";case "*"->"mul";default->throw new Unsupported();};
            // A naked name in + may be a string. Only other arithmetic
            // operators and integer literals force numeric operands.
            if(op.equals("add"))for(Node c:n.children())require(!c.tag().equals("name"));
            Term l=export(n.children().getFirst(),depth+1),r=export(n.children().getLast(),depth+1);
            String id="%v"+serial++;
            code.append(id+" = "+op+" i128 "+l.id+", "+r.id+"\n");
            return combine(n.value(),l,r,id,n.at());
        }
        String ir(int i){
            var args=new StringJoiner(", ");
            inputs.values().forEach(t->args.add("i128 "+t.id));
            return "define i128 @p"+i+"("+args+") {\n"+code+"ret i128 "+source.id+"\n}\n";
        }
        Term get(Map<String,Term> vars,String k){
            if(vars.containsKey(k))return vars.get(k);
            require(k.matches("[0-9]{1,20}"));
            return literal(k,root.at());
        }
        void read(String body){
            Map<String,Term> vars=new HashMap<>();
            inputs.values().forEach(t->vars.put(t.id,t));
            for(String line:body.strip().split("\\R")){
                String[] w=line.trim().replace(",","").split("\\s+");
                if(w.length==3&&w[0].equals("ret")&&w[1].equals("i128")){
                    Term out=get(vars,w[2]);
                    if(out.cost<source.cost&&out.poly.equals(source.poly))accepted.put(root,out.node);
                    return;
                }
                require(w.length==6&&w[1].equals("=")&&w[3].equals("i128"));
                Term l=get(vars,w[4]),r=get(vars,w[5]);
                String op=switch(w[2]){
                    case "add"->"+";case "sub"->"-";case "mul"->"*";
                    case "shl"->{
                        require(w[5].matches("[0-9]{1,2}")&&Integer.parseInt(w[5])<=61);
                        r=literal(Long.toString(1L<<Integer.parseInt(w[5])),root.at());yield "*";
                    }
                    default->throw new Unsupported();
                };
                vars.put(w[0],combine(op,l,r,w[0],root.at()));
            }
        }
    }
    private void collect(Node n){
        if(batch.size()>=128||!a.optStep())return;
        if(n.tag().equals("binary"))try{
            Unit u=new Unit(n);
            if(u.source.cost>=2&&!u.inputs.isEmpty()){batch.add(u);return;}
        }catch(Unsupported ignored){}
        n.children().forEach(this::collect);
    }
    private Node rewrite(Node n){
        if(accepted.containsKey(n))return accepted.get(n);
        if(n.children().isEmpty())return n;
        List<Node> children=new ArrayList<>();
        boolean changed=false;
        for(Node child:n.children()){
            Node next=rewrite(child);children.add(next);changed|=next!=child;
        }
        return changed?new Node(n.tag(),n.value(),n.at(),children):n;
    }
    Node optimize(Node program){
        String opt=System.getenv("VIREL_LLVM_OPT");
        if(opt==null)opt="opt-19";
        if(opt.isBlank()||opt.equals("off"))return program;
        collect(program);
        if(batch.isEmpty())return program;
        StringBuilder ir=new StringBuilder();
        for(int i=0;i<batch.size();i++)ir.append(batch.get(i).ir(i));
        try{
            Path dir=Files.createTempDirectory("virel-llvm");
            Path in=dir.resolve("in.ll"),out=dir.resolve("out.ll");
            try{
                Files.writeString(in,ir);
                Process p=new ProcessBuilder(opt,"-S","-passes=instcombine,reassociate,instcombine",
                    in.toString(),"-o",out.toString()).redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                try{
                    if(!p.waitFor(5,TimeUnit.SECONDS)||p.exitValue()!=0||Files.size(out)>1048576)return program;
                }finally{if(p.isAlive())p.destroyForcibly();}
                String result=Files.readString(out);
                for(int i=0;i<batch.size();i++){
                    int start=result.indexOf("@p"+i+"(");
                    if(start<0)continue;
                    int begin=result.indexOf('{',start),end=result.indexOf('}',start);
                    if(begin>=0&&end>begin)try{batch.get(i).read(result.substring(begin+1,end));}
                    catch(Unsupported ignored){}
                }
            }finally{Files.deleteIfExists(in);Files.deleteIfExists(out);Files.deleteIfExists(dir);}
        }catch(InterruptedException e){Thread.currentThread().interrupt();return program;}
        catch(IOException e){return program;}
        if(accepted.isEmpty())return program;
        System.out.println("LLVM verified polynomial candidates="+accepted.size());
        return rewrite(program);
    }
}
