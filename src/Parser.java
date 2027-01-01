import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class Parser {
    final List<Tok> ts;int i;
    static final Set<String> RESERVED=Set.of("func","return","class","extends","new","this","super","init","public","private","namespace","import","include","if","else","while","for","in","break","continue","and","or","not","true","false","null","const","try","catch","throw");
    static final Map<String,Integer> PREC=Map.ofEntries(Map.entry("or",1),Map.entry("and",2),Map.entry("|",3),Map.entry("^",4),Map.entry("&",5),Map.entry("==",6),Map.entry("!=",6),Map.entry("<",7),Map.entry("<=",7),Map.entry(">",7),Map.entry(">=",7),Map.entry("<<",8),Map.entry(">>",8),Map.entry("+",9),Map.entry("-",9),Map.entry("*",10),Map.entry("/",10),Map.entry("%",10),Map.entry("**",12));
    Parser(List<Tok> ts){this.ts=ts;}
    Tok cur(){return ts.get(i);} boolean is(String s){return cur().kind()!=Kind.STRING&&cur().kind()!=Kind.NUMBER&&cur().text().equals(s);} boolean eof(){return cur().kind()==Kind.EOF;}
    Tok pop(){Tok t=cur();if(!eof())i++;return t;} boolean match(String s){if(is(s)){pop();return true;}return false;}
    Tok need(String s){if(!is(s))throw new Diagnostic(cur(),"expected '"+s+"', got '"+cur().text()+"'");return pop();}
    Tok id(){Tok t=cur();if(t.kind()!=Kind.ID||RESERVED.contains(t.text()))throw new Diagnostic(t,"expected identifier");return pop();}
    // A module may declare an explicit universal node type named ".".
    // Keep normal qualified names unchanged; a lone dot is not a path prefix.
    Tok classId(){return is(".")?pop():id();}
    String classPath(){Tok token=classId();String name=token.text();if(!name.equals("."))while(match("."))name+="."+id().text();return name;}
    void sep(){while(cur().kind()==Kind.SEP)pop();} void nl(){while(cur().kind()==Kind.SEP&&!cur().text().equals(";"))pop();}
    Node n(String tag, String value,Tok t,Node... ch){return new Node(tag,value,t,List.of(ch));} Node list(String tag,String val,Tok t,List<Node> ch){return new Node(tag,val,t,ch);}
    Node program(){Tok t=cur();List<Node> a=new ArrayList<>();sep();while(!eof()){a.add(stmt());end();sep();}return list("program","",t,a);}
    void end(){if(cur().kind()!=Kind.SEP&&!is("}")&&!eof())throw new Diagnostic(cur(),"expected statement separator");}
    Node block(){Tok t=need("{");List<Node> a=new ArrayList<>();sep();while(!is("}")){if(eof())throw new Diagnostic(cur(),"unterminated block");a.add(stmt());end();sep();}pop();return list("block","",t,a);}
    Node stmt(){Tok t=cur();
        if(match("public")||match("private")){return n("visibility",t.text(),t,stmt());}
        if(match("func"))return fn(t,id().text());
        if(match("init"))return fn(t,"init");
        if(match("namespace")){String name=id().text();nl();return n("namespace",name,t,block());}
        if(match("class")){String name=classId().text();List<Node> a=new ArrayList<>();if(match("extends")){Tok p=cur();String base=classPath();if(name.equals("."))throw new Diagnostic(p,"root class cannot extend another class");a.add(n("base",base,p));}nl();a.add(block());return list("class",name,t,a);}
        if(match("import")||match("include")){Tok f=pop();if(f.kind()!=Kind.STRING)throw new Diagnostic(f,"expected module path string");return n(t.text(),f.text(),t);}
        if(match("if")){Node cond=cond();nl();Node yes=block();int old=i;nl();if(match("else")){nl();Node no=is("if")?stmt():block();return n("if","",t,cond,yes,no);}i=old;return n("if","",t,cond,yes);}
        if(match("while")){Node cond=cond();nl();return n("while","",t,cond,block());}
        if(match("for")){if(match("(")){nl();Node init=is(";")?n("empty","",cur()):simple();need(";");nl();Node condition=is(";")?n("boolean","true",cur()):expr(0);need(";");nl();Node step=is(")")?n("empty","",cur()):simple();nl();need(")");nl();return n("for","",t,init,condition,step,block());}Tok v=id();need("in");Node items=expr(0);nl();return n("foreach",v.text(),t,items,block());}
        if(match("return")){return cur().kind()==Kind.SEP||is("}")||eof()?n("return","",t):n("return","",t,expr(0));}
        if(match("break")||match("continue"))return n(t.text(),"",t);
        if(match("const")){Tok v=id();need("=");return n("const",v.text(),t,expr(0));}
        if(match("try")){nl();Node b=block();nl();need("catch");boolean p=match("(");Tok e=id();if(p)need(")");nl();return n("try",e.text(),t,b,block());}
        if(match("throw")) return n("throw","",t,expr(0));
        return simple();
    }
    Node fn(Tok t,String name){need("(");nl();List<Node> a=new ArrayList<>();if(!is(")")){do{nl();Tok x=id();a.add(n("parameter",x.text(),x));nl();}while(match(","));}need(")");nl();a.add(block());return list("func",name,t,a);}
    Node cond(){return expr(0);}
    Node simple(){Node a=expr(0);Tok t=cur();if(Set.of("=","+=","-=","*=","/=","%=").contains(t.text())&&t.kind()==Kind.SYMBOL){pop();lvalue(a);return n("assign",t.text(),t,a,expr(0));}return n("expression","",a.at(),a);}
    void lvalue(Node n){if(!Set.of("name","member","index").contains(n.tag()))throw new Diagnostic(n.at(),"expected assignable expression");}
    Node expr(int min){Node a=prefix();while(true){Tok op=cur();Integer p=PREC.get(op.text());if(p==null||p<min||op.kind()==Kind.STRING||op.kind()==Kind.NUMBER)break;pop();nl();Node b=expr(p+(op.text().equals("**")?0:1));a=n("binary",op.text(),op,a,b);}return a;}
    Node prefix(){Tok t=pop();Node a;
        if(t.kind()==Kind.NUMBER)a=n("number",t.text(),t);
        else if(t.kind()==Kind.STRING)a=n("string",t.text(),t);
        else if(t.text().equals("true")||t.text().equals("false"))a=n("boolean",t.text(),t);
        else if(t.text().equals("null"))a=n("null","",t);
        else if(t.text().equals("new")){String c=classPath();List<Node> args=arguments();a=list("new",c,t,args);
            // Contextual at. A store implements publish(path, instance).
            if(match("at")){
                Tok root=id();need(".");
                String path=id().text();
                while(match("."))path+="."+id().text();
                Node store=n("name",root.text(),root);
                a=n("call","",root,n("member","publish",root,store),n("string",path,root),a);
            }
        }
        else if(Set.of("-","+","!","not","~","#","++","--").contains(t.text())){Node b=expr(11);if(t.text().equals("++")||t.text().equals("--"))lvalue(b);return n("unary",t.text(),t,b);}
        else if(t.text().equals("(")){nl();a=expr(0);nl();need(")");}
        else if(t.text().equals("[")){List<Node> args=new ArrayList<>();nl();if(!is("]")){do{nl();if(is("]"))break;args.add(expr(0));nl();}while(match(","));}need("]");a=list("array","",t,args);}
        else if(t.text().equals("{")){List<Node> pairs=new ArrayList<>();nl();if(!is("}")){do{nl();if(is("}"))break;Node key=expr(0);need(":");nl();pairs.add(n("entry","",key.at(),key,expr(0)));nl();}while(match(","));}need("}");a=list("map","",t,pairs);}
        else if(t.text().equals("."))a=n("name",".",t);
        else if(t.kind()==Kind.ID&&(!RESERVED.contains(t.text())||t.text().equals("this")||t.text().equals("super")))a=n("name",t.text(),t);
        else throw new Diagnostic(t,"expected expression");
        while(true){Tok op=cur();if(match(".")){Tok name=id();a=n("member",name.text(),op,a);}else if(is("(")){List<Node> args=new ArrayList<>();args.add(a);args.addAll(arguments());a=list("call","",op,args);}else if(match("[")){nl();Node index=expr(0);nl();need("]");a=n("index","",op,a,index);}else if(match("++")||match("--")){lvalue(a);a=n("postfix",op.text(),op,a);}else break;}return a;
    }
    List<Node> arguments(){need("(");List<Node> args=new ArrayList<>();nl();if(!is(")")){do{nl();if(is(")"))break;args.add(expr(0));nl();}while(match(","));}need(")");return args;}
}
