import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Resolves local modules before machine code generation; no runtime loader or network. */
final class Modules {
    record Symbol(String key,String internal,String scope,boolean exported,Node node){}
    record Definition(Symbol symbol,Module module){}
    static final class Module {
        final Path path; final String prefix; final Node ast;
        final Map<String,Symbol> own=new LinkedHashMap<>(), imported=new LinkedHashMap<>();
        final Map<Node,Module> dependencies=new IdentityHashMap<>();
        final Set<String> globals=new LinkedHashSet<>();
        Module(Path p,int i,Node a){path=p;prefix="$m"+i+"$";ast=a;}
    }
    final Path root; final Map<Path,Module> loaded=new LinkedHashMap<>();
    final Set<Path> visiting=new LinkedHashSet<>(); final List<Definition> definitions=new ArrayList<>();
    final Incremental session;
    Modules(Path entry)throws IOException{this(entry,null);}
    Modules(Path entry,Incremental session)throws IOException{this.session=session;root=entry.toAbsolutePath().normalize().getParent().toRealPath();}
    static String qualify(String scope,String name){return scope.isEmpty()?name:scope+"."+name;}
    static String path(Node n){if(n.tag().equals("name"))return n.value();if(n.tag().equals("member")){String p=path(n.children().get(0));return p==null?null:p+"."+n.value();}return null;}
    static Node node(Node n,String value,List<Node> c){return new Node(n.tag(),value,n.at(),c);}
    static Node name(Node n,String v){return new Node("name",v,n.at(),List.of());}
    Diagnostic fail(Node n,String msg){return new Diagnostic(n.at(),msg);}
    static Node parseSource(String path,String text){
        List<Tok> tokens=new Lexer(text).run().stream()
            .map(t->new Tok(t.kind(),t.text(),t.line(),t.col(),path)).toList();
        return new Parser(tokens).program();
    }
    Module load(Path p,Node from)throws IOException{
        Path real;
        try{real=p.toRealPath();}catch(IOException e){if(from!=null)throw fail(from,"cannot read module: "+from.value());throw e;}
        if(!real.startsWith(root)||!Files.isRegularFile(real)){if(from!=null)throw fail(from,"module must be a file inside the entry directory");throw new IOException("entry outside project root");}
        if(visiting.contains(real))throw fail(from,"circular module dependency: "+root.relativize(real));
        Module old=loaded.get(real);if(old!=null)return old;
        String text=Files.readString(real,StandardCharsets.UTF_8),relative=root.relativize(real).toString();
        Node ast=session==null?parseSource(relative,text):session.parse(relative,text);
        Module m=new Module(real,loaded.size(),ast);loaded.put(real,m);visiting.add(real);
        for(Node n:m.ast.children()){
            if(n.tag().equals("import")||n.tag().equals("include")){
                Path rel;
                try{rel=Path.of(n.value());}catch(InvalidPathException e){throw fail(n,"invalid module path");}
                if(rel.isAbsolute())throw fail(n,"absolute module path forbidden");
                Path target=real.getParent().resolve(rel).normalize();
                if(!target.startsWith(root))throw fail(n,"module path escapes entry directory");
                Module dep=load(target,n);m.dependencies.put(n,dep);
                for(Symbol x:dep.own.values())if(x.exported){
                    Symbol prev=m.imported.putIfAbsent(x.key,x);
                    if(prev!=null&&prev!=x)throw fail(n,"ambiguous imported definition: "+x.key);
                }
            }
        }
        for(Node n:m.ast.children())collect(m,n,"",true);
        for(Node n:m.ast.children())if(!Set.of("func","const","visibility","namespace","import","include").contains(n.tag()))variables(n,m.globals);
        visiting.remove(real);return m;
    }
    void collect(Module m,Node raw,String scope,boolean inherited){
        Node n=raw;boolean exported=inherited;
        if(n.tag().equals("visibility")){exported=inherited&&n.value().equals("public");n=n.children().get(0);if(!Set.of("func","const","namespace","class").contains(n.tag()))throw fail(n,"visibility applies only to declarations");}
        if(n.tag().equals("namespace")){
            String inner=qualify(scope,n.value());
            for(Node x:n.children().get(0).children())collect(m,x,inner,exported);
        }else if(n.tag().equals("func")||n.tag().equals("const")||n.tag().equals("class")){
            if(n.tag().equals("class")&&n.value().equals(".")&&!scope.isEmpty())throw fail(n,"root class must be declared at module scope");
            String q=qualify(scope,n.value()), key=q+(n.tag().equals("func")?"/"+(n.children().size()-1):"");
            if(m!=arrays&&(q.equals("array.contains")||q.equals("array.indexOf")))throw fail(n,"reserved built-in name: "+q);
            if(Set.of("io.print","io.println","hardware.halt","array.empty","array.fill","bind","function").contains(q)||LibSignatures.STRING_BUILTINS.containsKey(q)||LibSignatures.MAP_BUILTINS.containsKey(q)||(LibSignatures.CORE_BUILTINS.containsKey(q)&&!q.startsWith("math."))||LibSignatures.IO_BUILTINS.containsKey(q)||LibSignatures.TEXT_BUILTINS.containsKey(q)||LibSignatures.ARRAY_BUILTINS.containsKey(q)||LibSignatures.CAP_BUILTINS.contains(q))throw fail(n,"reserved built-in name: "+q);
            Symbol sym=new Symbol(key,m.prefix+q,scope,exported,n);
            if(m.own.putIfAbsent(key,sym)!=null||m.imported.containsKey(key))throw fail(n,"duplicate or imported definition: "+key);
            definitions.add(new Definition(sym,m));
        }else if(!scope.isEmpty())throw fail(n,"namespace currently permits declarations only");
    }
    void variables(Node n,Set<String> out){
        if(Set.of("func","class","namespace","const").contains(n.tag()))return;
        if(n.tag().equals("assign")&&n.children().get(0).tag().equals("name"))out.add(n.children().get(0).value());
        if(n.tag().equals("foreach")||n.tag().equals("try"))out.add(n.value());
        for(Node c:n.children())variables(c,out);
    }
    Module math,arrays;
    static final Set<String> arrayNames=Set.of("array.indexOf/2","array.contains/2");
    private static final int ARRAY_MODULE=-2;
    static boolean isArraySearch(String key){
        String prefix="$m"+ARRAY_MODULE+"$";
        return key.startsWith(prefix)&&arrayNames.contains(key.substring(prefix.length()));
    }
    Symbol lookup(Module m,String scope,String key,Node at){
        String s=scope;
        while(true){
            String q=qualify(s,key);Symbol x=m.own.get(q);
            if(x!=null){
                if(!x.exported&&!x.scope.isEmpty()&&!scope.equals(x.scope)&&!scope.startsWith(x.scope+"."))throw fail(at,"private definition: "+key);
                return x;
            }
            x=m.imported.get(q);if(x!=null)return x;
            if(s.isEmpty()&&arrays!=null&&arrayNames.contains(key))return arrays.own.get(key);
            if(s.isEmpty())return math!=null&&MathLibrary.names.contains(key)?math.own.get(key):null;int dot=s.lastIndexOf('.');s=dot<0?"":s.substring(0,dot);
        }
    }
    boolean dynamicReceiver(Node n,Set<String> locals){
        while(n.tag().equals("member"))n=n.children().get(0);
        return !n.tag().equals("name")||locals.contains(n.value())||n.value().equals("this");
    }
    Node namedFunctionReference(Module m,Node n,String scope,String path,Integer arity){
        if(path==null)return null;Symbol chosen=null;int actual=-1;
        for(int i=0;i<=64;i++){if(arity!=null&&i!=arity)continue;Symbol x=lookup(m,scope,path+"/"+i,n);if(x!=null&&x.node.tag().equals("func")){if(chosen!=null)throw fail(n,"ambiguous function reference: "+path+"; use function(name, arity)");chosen=x;actual=i;}}
        return chosen==null?null:new Node("funcref",chosen.internal+"/"+actual,n.at(),List.of());
    }
    Node rewrite(Module m,Node n,String scope,Set<String> locals,boolean top){
        if(Set.of("import","include","namespace","func","const","visibility","class").contains(n.tag()))throw fail(n,"declaration or module directive must be at module/namespace level");
        if(n.tag().equals("new")){
            Symbol x=lookup(m,scope,n.value(),n);if(x==null||!x.node.tag().equals("class"))throw fail(n,"unknown class: "+n.value());
            return node(n,x.internal,n.children().stream().map(c->rewrite(m,c,scope,locals,top)).toList());
        }
        if(n.tag().equals("call")){
            Node target=n.children().get(0);
            if(target.tag().equals("name")&&target.value().equals("function")&&!locals.contains("function")){
                if(n.children().size()!=3||!n.children().get(2).tag().equals("number"))throw fail(n,"function(name, arity) requires a literal arity");
                int arity;try{arity=Integer.parseInt(n.children().get(2).value());}catch(NumberFormatException e){throw fail(n,"invalid function arity");}
                if(arity<0||arity>64)throw fail(n,"function arity must be 0..64");
                Node ref=namedFunctionReference(m,n,scope,path(n.children().get(1)),arity);if(ref==null)throw fail(n,"unknown function reference");return ref;
            }
            if (target.tag().equals("null") || ("array.empty".equals(path(target)) && !locals.contains("array"))) {
                if (n.children().size()!=2) throw fail(n,"typed literal requires one class name");
                String type=path(n.children().get(1));
                Symbol declaration=type==null?null:lookup(m,scope,type,n);
                if (declaration==null || !declaration.node.tag().equals("class"))
                    throw fail(n,"typed literal requires a visible class name");
                return new Node(target.tag().equals("null")?"typednull":"emptyobjects",declaration.internal,n.at(),List.of());
            }
            if((target.tag().equals("name")&&locals.contains(target.value()))||(!target.tag().equals("name")&&!target.tag().equals("member"))){
                return new Node("valuecall","",n.at(),n.children().stream().map(c->rewrite(m,c,scope,locals,top)).toList());
            }
            boolean superCtor=target.tag().equals("name")&&target.value().equals("super");
            boolean superMethod=target.tag().equals("member")&&target.children().get(0).tag().equals("name")&&target.children().get(0).value().equals("super");
            if(superCtor||superMethod){
                List<Node> c=new ArrayList<>();c.add(name(target,"this"));
                for(int i=1;i<n.children().size();i++)c.add(rewrite(m,n.children().get(i),scope,locals,top));
                return new Node(superCtor?"supercall":"supermethod",superCtor?"":target.value(),n.at(),c);
            }
            if(target.tag().equals("member")&&dynamicReceiver(target.children().get(0),locals)){
                List<Node> c=new ArrayList<>();c.add(rewrite(m,target.children().get(0),scope,locals,top));
                for(int i=1;i<n.children().size();i++)c.add(rewrite(m,n.children().get(i),scope,locals,top));
                return new Node("methodcall",target.value(),n.at(),c);
            }
            String p=path(target);Symbol x=p==null?null:lookup(m,scope,p+"/"+(n.children().size()-1),n);
            List<Node> c=new ArrayList<>();c.add(x==null?target:name(target,x.internal));
            for(int i=1;i<n.children().size();i++)c.add(rewrite(m,n.children().get(i),scope,locals,top));
            return node(n,n.value(),c);
        }
        if(n.tag().equals("name")||n.tag().equals("member")){
            if(n.tag().equals("member")&&n.children().get(0).tag().equals("name")&&n.children().get(0).value().equals("super"))return new Node("supermember",n.value(),n.at(),List.of(name(n,"this")));
            if(n.tag().equals("member")&&dynamicReceiver(n.children().get(0),locals))return node(n,n.value(),List.of(rewrite(m,n.children().get(0),scope,locals,top)));
            String p=path(n);
            if(n.tag().equals("name")&&locals.contains(p))return top?name(n,m.prefix+p):n;
            Symbol x=p==null?null:lookup(m,scope,p,n);
            if(x!=null)return name(n,x.internal);
            Node ref=namedFunctionReference(m,n,scope,p,null);if(ref!=null)return ref;
            if(top&&n.tag().equals("name"))return name(n,m.prefix+p);
        }
        if(n.tag().equals("foreach")&&!locals.contains(n.value())&&lookup(m,scope,n.value(),n)!=null)throw fail(n,"foreach binding collides with constant");
        return node(n,top&&(n.tag().equals("foreach")||n.tag().equals("try"))?m.prefix+n.value():n.value(),n.children().stream().map(c->rewrite(m,c,scope,locals,top)).toList());
    }
    Node functionDefinition(Module m,Node n,String scope,String name,boolean method){
        List<Node> c=new ArrayList<>(n.children().subList(0,n.children().size()-1));
        Set<String> locals=new LinkedHashSet<>();for(Node p:c)locals.add(p.value());
        if(method)locals.add("this");
        Node body=n.children().get(n.children().size()-1);Set<String> assigned=new LinkedHashSet<>();variables(body,assigned);
        for(String v:assigned){if(!locals.contains(v)&&lookup(m,scope,v,n)!=null)throw fail(n,"variable collides with constant: "+v);locals.add(v);}
        c.add(rewrite(m,body,scope,locals,false));return node(n,name,c);
    }
    Node definition(Definition d){
        Symbol x=d.symbol;Module m=d.module;Node n=x.node;
        if(n.tag().equals("const"))return node(n,x.internal,List.of(rewrite(m,n.children().get(0),x.scope,Set.of(),false)));
        if(n.tag().equals("class")){
            List<Node> parts=new ArrayList<>();
            if(n.children().size()==2){Node base=n.children().get(0);Symbol b=lookup(m,x.scope,base.value(),base);if(b==null||!b.node.tag().equals("class"))throw fail(base,"unknown base class: "+base.value());parts.add(node(base,b.internal,List.of()));}
            Node b=n.children().get(n.children().size()-1);List<Node> members=new ArrayList<>();
            for(Node raw:b.children()){
                Node member=raw.tag().equals("visibility")?raw.children().get(0):raw;
                Node changed;
                if(member.tag().equals("func"))changed=functionDefinition(m,member,x.scope,member.value(),true);
                else if(member.tag().equals("assign")&&member.value().equals("=")&&member.children().get(0).tag().equals("name"))
                    changed=node(member,member.value(),List.of(member.children().get(0),rewrite(m,member.children().get(1),x.scope,Set.of(),false)));
                else throw fail(member,"class members must be initialized fields or methods");
                members.add(raw.tag().equals("visibility")?node(raw,raw.value(),List.of(changed)):changed);
            }
            parts.add(node(b,b.value(),members));return node(n,x.internal,parts);
        }
        return functionDefinition(m,n,x.scope,x.internal,false);
    }
    void initialize(Module m,List<Node> out,Set<Module> initialized){
        if(!initialized.add(m))return;
        for(String v:m.globals)if(lookup(m,"",v,m.ast)!=null)throw fail(m.ast,"variable collides with constant: "+v);
        // Include executes once per linked module, dependency in source order.
        for(Node n:m.ast.children()){
            if(n.tag().equals("include"))initialize(m.dependencies.get(n),out,initialized);
            else if(!Set.of("import","namespace","func","const","class","visibility").contains(n.tag())){
                out.add(rewrite(m,n,"",m.globals,true));
            }
        }
    }
    boolean usesLibrary(Node n,String ns,Set<String> names){
        if(n.tag().equals("member")&&n.children().getFirst().tag().equals("name")
                &&n.children().getFirst().value().equals(ns))
            for(String key:names)if(key.equals(ns+"."+n.value())||key.startsWith(ns+"."+n.value()+"/"))return true;
        for(Node child:n.children())if(usesLibrary(child,ns,names))return true;
        return false;
    }
    Node link(Path entry)throws IOException{
        Module m=load(entry.toAbsolutePath().normalize(),null);List<Node> all=new ArrayList<>();
        if(loaded.values().stream().anyMatch(file->usesLibrary(file.ast,"math",MathLibrary.names))){
            math=new Module(root,-1,parseSource("<math>",MathLibrary.source()));
            for(Node n:math.ast.children())collect(math,n,"",true);
        }
        if(loaded.values().stream().anyMatch(file->usesLibrary(file.ast,"array",arrayNames))){
            try(var in=Modules.class.getResourceAsStream("/stdlib/array.vir")){
                if(in==null)throw new IOException("missing stdlib/array.vir");
                arrays=new Module(root,ARRAY_MODULE,parseSource("<array>",new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)));
            }
            for(Node n:arrays.ast.children())collect(arrays,n,"",true);
        }
        for(Definition d:definitions)all.add(definition(d));
        initialize(m,all,new HashSet<>());return node(m.ast,"",all);
    }
}
