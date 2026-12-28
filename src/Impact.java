import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Conservative, flow-insensitive source dependency graph. Diagnostic only. */
final class Impact {
    static final String STATE="state:shared-object";
    static final Set<String> PURE=Set.of("array.fill","string","string.length","string.codePointAt","string.fromCodePoint","string.slice","string.indexOf","string.contains","map.get","map.put","map.remove","map.contains","map.keys","map.values","map.merge","map.empty","Memory.sizeOf","Memory.pageSize");
    static final class Limit extends RuntimeException {}
    record Proc(String key,List<Node> params,Node body){}
    final Map<String,Proc> procs=new LinkedHashMap<>();
    final Map<String,Set<String>> edges=new LinkedHashMap<>();
    final Set<String> sources=new LinkedHashSet<>(),tainted=new LinkedHashSet<>();
    long budget;int id;boolean complete=true;
    Impact(long budget){this.budget=budget;}
    void tick(){if(budget--<=0)throw new Limit();}
    void node(String n){tick();edges.computeIfAbsent(n,k->new LinkedHashSet<>());}
    void edge(String from,String to){node(from);node(to);edges.get(from).add(to);}
    String var(String scope,String n){return scope+"::"+n;}
    String control(String scope){return scope+"::@control";}
    String ret(String scope){return scope+"::@return";}
    String effects(String scope){return scope+"::@effects";}
    String point(String scope,Node n,String kind){String key=scope+"::@"+kind+"#"+(++id)+"@"+n.at().line()+":"+n.at().col();node(key);return key;}
    void external(String dst){tick();sources.add(dst);}
    String path(Node n){if(n.tag().equals("name"))return n.value();if(n.tag().equals("member"))return path(n.children().get(0))+"."+n.value();return "?";}
    String root(Node n,String scope){return switch(n.tag()){case "name"->var(scope,n.value());case "index"->root(n.children().get(0),scope);default->STATE;};}
    void write(Node l,String scope,String value,String ctrl,boolean compound){
        String dest=root(l,scope);edge(value,dest);edge(ctrl,dest);
        if(l.tag().equals("index")||l.tag().equals("member")||l.tag().equals("supermember")){edge(expr(l,scope,ctrl),dest);if(!l.tag().equals("index")){edge(dest,STATE);edge(dest,effects(scope));}}
        if(compound)edge(dest,value);
    }
    String expr(Node n,String scope,String ctrl){
        tick();if(n.tag().equals("name")){String v=var(scope,n.value());node(v);return v;}
        String detail=n.tag().equals("call")?":"+path(n.children().get(0)):Set.of("methodcall","supermethod","new").contains(n.tag())?":"+n.value():"";
        String out=point(scope,n,n.tag()+detail);
        switch(n.tag()){
            case "number","string","boolean","null","funcref"->{}
            case "call"->{
                String name=path(n.children().get(0));List<String> args=new ArrayList<>();
                for(int i=1;i<n.children().size();i++)args.add(expr(n.children().get(i),scope,ctrl));
                Proc p=procs.get(name+"/"+args.size());
                if(p!=null){edge(ctrl,control(p.key));for(int i=0;i<args.size();i++)edge(args.get(i),var(p.key,p.params.get(i).value()));edge(ret(p.key),out);String e=point(scope,n,"invoke-effects");edge(effects(p.key),e);edge(ctrl,e);edge(e,effects(scope));}
                else if(name.equals("io.print")||name.equals("io.println")||name.equals("io.write")||name.equals("hardware.halt")||name.equals("assert")){
                    String sink=point(scope,n,"effect:"+name);for(String a:args)edge(a,sink);edge(ctrl,sink);edge(sink,out);edge(sink,effects(scope));
                }else if(PURE.contains(name)||LibSignatures.CORE_BUILTINS.containsKey(name)||(LibSignatures.ARRAY_BUILTINS.containsKey(name)&&!Set.of("array.map","array.filter").contains(name))||LibSignatures.TEXT_BUILTINS.containsKey(name)){for(String a:args)edge(a,out);if(name.equals("Memory.sizeOf"))edge(STATE,out);}
                else {for(String a:args)edge(a,out);edge(ctrl,out);external(out);edge(out,effects(scope));if(!name.equals("device.get")&&!name.equals("hardware.register"))edge(out,STATE);}
            }
            case "methodcall","supercall","supermethod","new"->{
                // Dispatch and constructor effects are conservatively unknown.
                for(Node c:n.children())edge(expr(c,scope,ctrl),out);
                edge(ctrl,out);edge(STATE,out);external(out);edge(out,STATE);edge(out,effects(scope));
            }
            case "member","supermember"->{for(Node c:n.children())edge(expr(c,scope,ctrl),out);edge(STATE,out);}
            case "unary","postfix"->{String a=expr(n.children().get(0),scope,ctrl);edge(a,out);if(n.value().equals("++")||n.value().equals("--"))write(n.children().get(0),scope,out,ctrl,true);}
            case "binary"->{
                String l=expr(n.children().get(0),scope,ctrl);edge(l,out);
                String rightCtrl=ctrl;if(n.value().equals("and")||n.value().equals("or")){rightCtrl=point(scope,n,"short-control");edge(ctrl,rightCtrl);edge(l,rightCtrl);}
                edge(expr(n.children().get(1),scope,rightCtrl),out);
            }
            default->{for(Node c:n.children())edge(expr(c,scope,ctrl),out);if(!Set.of("array","map","entry","index").contains(n.tag())){external(out);edge(out,STATE);}}
        }
        return out;
    }
    void stmt(Node n,String scope,String ctrl){
        tick();
        switch(n.tag()){
            case "program","block"->{for(Node c:n.children())stmt(c,scope,ctrl);}
            case "expression"->expr(n.children().get(0),scope,ctrl);
            case "assign"->{String v=expr(n.children().get(1),scope,ctrl);write(n.children().get(0),scope,v,ctrl,!n.value().equals("="));}
            case "throw"->{edge(expr(n.children().get(0),scope,ctrl),effects(scope));edge(ctrl,effects(scope));}
            case "try"->{stmt(n.children().get(0),scope,ctrl);String caught=var(scope,n.value());external(caught);edge(ctrl,caught);stmt(n.children().get(1),scope,caught);}
            case "return"->{edge(ctrl,ret(scope));if(!n.children().isEmpty())edge(expr(n.children().get(0),scope,ctrl),ret(scope));}
            case "if","while"->{String c=point(scope,n,"branch-control");edge(ctrl,c);edge(expr(n.children().get(0),scope,ctrl),c);for(int i=1;i<n.children().size();i++)stmt(n.children().get(i),scope,c);}
            case "for"->{stmt(n.children().get(0),scope,ctrl);String c=point(scope,n,"loop-control");edge(ctrl,c);edge(expr(n.children().get(1),scope,ctrl),c);stmt(n.children().get(3),scope,c);stmt(n.children().get(2),scope,c);}
            case "foreach"->{String c=point(scope,n,"loop-control"),seq=expr(n.children().get(0),scope,ctrl);edge(ctrl,c);edge(seq,c);edge(seq,var(scope,n.value()));edge(c,var(scope,n.value()));stmt(n.children().get(1),scope,c);}
            case "func","class","const","empty","break","continue"->{}
            default->{String x=point(scope,n,"unknown-statement");external(x);edge(x,STATE);edge(x,ret(scope));}
        }
    }
    String run(Node linked){
        try{
            node(STATE);
            for(Node n:linked.children()){tick();if(n.tag().equals("func")){List<Node> ps=n.children().subList(0,n.children().size()-1);String key=n.value()+"/"+ps.size();procs.put(key,new Proc(key,ps,n.children().get(n.children().size()-1)));}}
            stmt(linked,"entry",control("entry"));
            for(Proc p:procs.values()){node(control(p.key));node(ret(p.key));node(effects(p.key));stmt(p.body,p.key,control(p.key));}
            ArrayDeque<String> pending=new ArrayDeque<>();for(String s:sources){tick();pending.add(s);tainted.add(s);}
            while(!pending.isEmpty()){tick();String x=pending.removeFirst();for(String y:edges.getOrDefault(x,Set.of())){tick();if(tainted.add(y))pending.add(y);}}
        }catch(Limit e){complete=false;}
        // An incomplete report labels every conclusion unknown. It never authorizes a rewrite.
        StringBuilder b=new StringBuilder("Virel impact graph v1\ncomplete="+complete+"\n");
        if(!complete)return b.append("classification=unknown (budget exhausted)\n").toString();
        for(String x:sources)b.append("source\t").append(x).append('\n');
        for(String x:edges.keySet())b.append(tainted.contains(x)?"affected\t":"unmarked\t").append(x).append('\n');
        for(var e:edges.entrySet())for(String y:e.getValue())b.append("edge\t").append(e.getKey()).append('\t').append(y).append('\n');
        return b.toString();
    }
}
