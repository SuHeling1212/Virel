import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bootstrap compiler. Java 21 source-file launcher; no external Java dependencies. */
public final class Virelc {
    enum Kind { ID, NUMBER, STRING, SYMBOL, SEP, EOF }
    record Tok(Kind kind, String text, int line, int col) {
        public String toString() { return kind+"("+text.replace("\n","\\n")+")@"+line+":"+col; }
    }
    static final class Diagnostic extends RuntimeException {
        Diagnostic(int line,int col,String msg){super(line+":"+col+": "+msg);}
        Diagnostic(Tok t,String msg){this(t.line,t.col,msg);}
    }
    static final class Lexer {
        final String s; int i,line=1,col=1;
        final List<Tok> out=new ArrayList<>();
        Lexer(String s){this.s=s;}
        char peek(int n){return i+n<s.length()?s.charAt(i+n):'\0';}
        char take(){char c=s.charAt(i++);if(c=='\n'){line++;col=1;}else col++;return c;}
        boolean starts(String p){return s.startsWith(p,i);}
        List<Tok> run(){
            while(i<s.length()){
                int l=line,c=col; char ch=peek(0);
                if(ch==' '||ch=='\t'||ch=='\r'){take();continue;}
                if(ch=='\n'||ch==';'){out.add(new Tok(Kind.SEP,String.valueOf(take()),l,c));continue;}
                if(starts("//")){while(i<s.length()&&peek(0)!='\n')take();continue;}
                if(starts("/*")){take();take();while(i<s.length()&&!starts("*/")){if(peek(0)=='\n')out.add(new Tok(Kind.SEP,"\n",line,col));take();}if(i==s.length())throw new Diagnostic(l,c,"unterminated comment");take();take();continue;}
                if(Character.isLetter(ch)||ch=='_'){
                    int start=i;take();while(i<s.length()&&(Character.isLetterOrDigit(peek(0))||peek(0)=='_'))take();
                    out.add(new Tok(Kind.ID,s.substring(start,i),l,c));continue;
                }
                if(ch>='0'&&ch<='9'){
                    int start=i;take();
                    if(ch=='0'&&(peek(0)=='x'||peek(0)=='X')){take();int begin=i;while(i<s.length()&&Character.digit(peek(0),16)>=0)take();if(i==begin)throw new Diagnostic(l,c,"expected hex digits");}
                    else {while(peek(0)>='0'&&peek(0)<='9')take();if(peek(0)=='.'&&peek(1)>='0'&&peek(1)<='9'){take();while(peek(0)>='0'&&peek(0)<='9')take();}if(peek(0)=='e'||peek(0)=='E'){take();if(peek(0)=='+'||peek(0)=='-')take();int begin=i;while(peek(0)>='0'&&peek(0)<='9')take();if(begin==i)throw new Diagnostic(l,c,"expected exponent digits");}}
                    out.add(new Tok(Kind.NUMBER,s.substring(start,i),l,c));continue;
                }
                if(ch=='"'){
                    take();StringBuilder b=new StringBuilder();boolean closed=false;
                    while(i<s.length()){char x=take();if(x=='"'){closed=true;break;}if(x=='\\'){if(i==s.length())break;char e=take();b.append(switch(e){case 'n'->'\n';case 'r'->'\r';case 't'->'\t';case '"'->'"';case '\\'->'\\';case '0'->'\0';default->throw new Diagnostic(line,col-1,"unknown escape: "+e);});}else b.append(x);}
                    if(!closed)throw new Diagnostic(l,c,"unterminated string");out.add(new Tok(Kind.STRING,b.toString(),l,c));continue;
                }
                String op=null;for(String o:List.of("**","++","--","+=","-=","*=","/=","%=","==","!=","<=",">=","<<",">>"))if(starts(o)){op=o;break;}
                if(op!=null){for(int j=0;j<op.length();j++)take();out.add(new Tok(Kind.SYMBOL,op,l,c));continue;}
                if("(){}[],:.+-*/%<>=!~&|^#".indexOf(ch)>=0){take();out.add(new Tok(Kind.SYMBOL,String.valueOf(ch),l,c));continue;}
                throw new Diagnostic(l,c,"unexpected character: "+ch);
            }out.add(new Tok(Kind.EOF,"",line,col));return List.copyOf(out);
        }
    }
    // Generic immutable AST, with source location and structural children; type checking is separate.
    record Node(String tag,String value,Tok at,List<Node> children){
        Node { children=List.copyOf(children); }
        String dump(){StringBuilder b=new StringBuilder();dump(b,0);return b.toString();}
        void dump(StringBuilder b,int depth){b.append("  ".repeat(depth)).append(tag);if(!value.isEmpty())b.append(" ").append(value.replace("\n","\\n").replace("\r","\\r"));b.append('\n');children.forEach(n->n.dump(b,depth+1));}
    }
    static final class Parser {
        final List<Tok> ts;int i;
        static final Set<String> RESERVED=Set.of("func","return","class","extends","new","this","super","init","public","private","namespace","import","include","if","else","while","for","in","break","continue","and","or","not","true","false","null","const","try","catch","throw");
        static final Map<String,Integer> PREC=Map.ofEntries(Map.entry("or",1),Map.entry("and",2),Map.entry("|",3),Map.entry("^",4),Map.entry("&",5),Map.entry("==",6),Map.entry("!=",6),Map.entry("<",7),Map.entry("<=",7),Map.entry(">",7),Map.entry(">=",7),Map.entry("<<",8),Map.entry(">>",8),Map.entry("+",9),Map.entry("-",9),Map.entry("*",10),Map.entry("/",10),Map.entry("%",10),Map.entry("**",12));
        Parser(List<Tok> ts){this.ts=ts;}
        Tok cur(){return ts.get(i);} boolean is(String s){return cur().kind!=Kind.STRING&&cur().kind!=Kind.NUMBER&&cur().text.equals(s);} boolean eof(){return cur().kind==Kind.EOF;}
        Tok pop(){Tok t=cur();if(!eof())i++;return t;} boolean match(String s){if(is(s)){pop();return true;}return false;}
        Tok need(String s){if(!is(s))throw new Diagnostic(cur(),"expected '"+s+"', got '"+cur().text+"'");return pop();}
        Tok id(){Tok t=cur();if(t.kind!=Kind.ID||RESERVED.contains(t.text))throw new Diagnostic(t,"expected identifier");return pop();}
        void sep(){while(cur().kind==Kind.SEP)pop();} void nl(){while(cur().kind==Kind.SEP&&!cur().text.equals(";"))pop();}
        Node n(String tag, String value,Tok t,Node... ch){return new Node(tag,value,t,List.of(ch));} Node list(String tag,String val,Tok t,List<Node> ch){return new Node(tag,val,t,ch);}
        Node program(){Tok t=cur();List<Node> a=new ArrayList<>();sep();while(!eof()){a.add(stmt());end();sep();}return list("program","",t,a);}
        void end(){if(cur().kind!=Kind.SEP&&!is("}")&&!eof())throw new Diagnostic(cur(),"expected statement separator");}
        Node block(){Tok t=need("{");List<Node> a=new ArrayList<>();sep();while(!is("}")){if(eof())throw new Diagnostic(cur(),"unterminated block");a.add(stmt());end();sep();}pop();return list("block","",t,a);}
        Node stmt(){Tok t=cur();
            if(match("public")||match("private")){return n("visibility",t.text,t,stmt());}
            if(match("func"))return fn(t,id().text);
            if(match("init"))return fn(t,"init");
            if(match("namespace")){String name=id().text;nl();return n("namespace",name,t,block());}
            if(match("class")){String name=id().text;List<Node> a=new ArrayList<>();if(match("extends")){Tok p=id();a.add(n("base",p.text,p));}nl();a.add(block());return list("class",name,t,a);}
            if(match("import")||match("include")){Tok f=pop();if(f.kind!=Kind.STRING)throw new Diagnostic(f,"expected module path string");return n(t.text,f.text,t);}
            if(match("if")){Node cond=cond();nl();Node yes=block();int old=i;nl();if(match("else")){nl();Node no=is("if")?stmt():block();return n("if","",t,cond,yes,no);}i=old;return n("if","",t,cond,yes);}
            if(match("while")){Node cond=cond();nl();return n("while","",t,cond,block());}
            if(match("for")){if(match("(")){nl();Node init=is(";")?n("empty","",cur()):simple();need(";");nl();Node condition=is(";")?n("boolean","true",cur()):expr(0);need(";");nl();Node step=is(")")?n("empty","",cur()):simple();nl();need(")");nl();return n("for","",t,init,condition,step,block());}Tok v=id();need("in");Node items=expr(0);nl();return n("foreach",v.text,t,items,block());}
            if(match("return")){return cur().kind==Kind.SEP||is("}")||eof()?n("return","",t):n("return","",t,expr(0));}
            if(match("break")||match("continue"))return n(t.text,"",t);
            if(match("const")){Tok v=id();need("=");return n("const",v.text,t,expr(0));}
            if(match("try")){nl();Node b=block();nl();need("catch");boolean p=match("(");Tok e=id();if(p)need(")");nl();return n("try",e.text,t,b,block());}
            if(match("throw")) return n("throw","",t,expr(0));
            return simple();
        }
        Node fn(Tok t,String name){need("(");nl();List<Node> a=new ArrayList<>();if(!is(")")){do{nl();Tok x=id();a.add(n("parameter",x.text,x));nl();}while(match(","));}need(")");nl();a.add(block());return list("func",name,t,a);}
        Node cond(){return expr(0);}
        Node simple(){Node a=expr(0);Tok t=cur();if(Set.of("=","+=","-=","*=","/=","%=").contains(t.text)&&t.kind==Kind.SYMBOL){pop();lvalue(a);return n("assign",t.text,t,a,expr(0));}return n("expression","",a.at,a);}
        void lvalue(Node n){if(!Set.of("name","member","index").contains(n.tag))throw new Diagnostic(n.at,"expected assignable expression");}
        Node expr(int min){Node a=prefix();while(true){Tok op=cur();Integer p=PREC.get(op.text);if(p==null||p<min||op.kind==Kind.STRING||op.kind==Kind.NUMBER)break;pop();nl();Node b=expr(p+(op.text.equals("**")?0:1));a=n("binary",op.text,op,a,b);}return a;}
        Node prefix(){Tok t=pop();Node a;
            if(t.kind==Kind.NUMBER)a=n("number",t.text,t);
            else if(t.kind==Kind.STRING)a=n("string",t.text,t);
            else if(t.text.equals("true")||t.text.equals("false"))a=n("boolean",t.text,t);
            else if(t.text.equals("null"))a=n("null","",t);
            else if(t.text.equals("new")){Tok c=id();List<Node> args=arguments();a=list("new",c.text,t,args);}
            else if(Set.of("-","+","!","not","~","#","++","--").contains(t.text)){Node b=expr(11);if(t.text.equals("++")||t.text.equals("--"))lvalue(b);return n("unary",t.text,t,b);}
            else if(t.text.equals("(")){nl();a=expr(0);nl();need(")");}
            else if(t.text.equals("[")){List<Node> args=new ArrayList<>();nl();if(!is("]")){do{nl();if(is("]"))break;args.add(expr(0));nl();}while(match(","));}need("]");a=list("array","",t,args);}
            else if(t.text.equals("{")){List<Node> pairs=new ArrayList<>();nl();if(!is("}")){do{nl();if(is("}"))break;Node key=expr(0);need(":");nl();pairs.add(n("entry","",key.at,key,expr(0)));nl();}while(match(","));}need("}");a=list("map","",t,pairs);}
            else if(t.kind==Kind.ID&&(!RESERVED.contains(t.text)||t.text.equals("this")||t.text.equals("super")))a=n("name",t.text,t);
            else throw new Diagnostic(t,"expected expression");
            while(true){Tok op=cur();if(match(".")){Tok name=id();a=n("member",name.text,op,a);}else if(is("(")){List<Node> args=new ArrayList<>();args.add(a);args.addAll(arguments());a=list("call","",op,args);}else if(match("[")){nl();Node index=expr(0);nl();need("]");a=n("index","",op,a,index);}else if(match("++")||match("--")){lvalue(a);a=n("postfix",op.text,op,a);}else break;}return a;
        }
        List<Node> arguments(){need("(");List<Node> args=new ArrayList<>();nl();if(!is(")")){do{nl();if(is(")"))break;args.add(expr(0));nl();}while(match(","));}need(")");return args;}
    }
    /** P2 bootstrap, restricted freestanding backend. All encodings are project-owned. */
    static final class Arm64 {
        static final long LOAD = 0x40080000L;
        static final long UART = 0x09000000L;
        final ArrayList<Integer> code = new ArrayList<>();
        final Map<String,Object> constants = new LinkedHashMap<>();
        boolean halted;
        void emit(int instruction){code.add(instruction);}
        void imm(int rd,long value){emit(0xd2800000 | ((int)(value&0xffff)<<5) | rd);for(int i=1;i<4;i++){int part=(int)((value>>>(16*i))&0xffff);if(part!=0)emit(0xf2800000 | (i<<21) | (part<<5) | rd);}}
        void store32(int rd,int rn,int offset){if((offset&3)!=0||offset<0||offset>16380)throw new IllegalArgumentException("unaligned offset");emit(0xb9000000 | ((offset/4)<<10) | (rn<<5) | rd);}
        void load32(int rd,int rn,int offset){emit(0xb9400000 | ((offset/4)<<10) | (rn<<5) | rd);}
        void writeReg(int offset,int value){imm(1,value);store32(1,0,offset);}
        void putByte(int b){
            // PL011 UARTFR.TXFF, bit 5: wait while transmit FIFO is full.
            load32(2,0,0x18);
            emit(0x37000000 | (5<<19) | ((-1 & 0x3fff)<<5) | 2);
            imm(1,b&255);store32(1,0,0);
        }
        void print(String s){for(byte b:s.getBytes(StandardCharsets.UTF_8))putByte(b);}
        void halt(){emit(0xd503205f);emit(0x17ffffff);halted=true;}
        Object evaluate(Node n){
            return switch(n.tag){
                case "number" -> {try{yield n.value.startsWith("0x")||n.value.startsWith("0X")?new BigInteger(n.value.substring(2),16):new BigInteger(n.value);}catch(NumberFormatException e){throw unsupported(n,"P2 supports exact integer literals only");}}
                case "string" -> n.value;
                case "boolean" -> n.value.equals("true");
                case "name" -> {if(!constants.containsKey(n.value))throw unsupported(n,"unknown compile-time constant: "+n.value);yield constants.get(n.value);}
                case "unary" -> {Object a=evaluate(n.children.get(0));yield switch(n.value){case "+"->integer(a,n);case "-"->integer(a,n).negate();case "!","not"->!bool(a,n);default->throw unsupported(n,"unsupported unary operation: "+n.value);};}
                case "binary" -> {
                    Object a=evaluate(n.children.get(0));
                    if(n.value.equals("and")&&!bool(a,n))yield false;
                    if(n.value.equals("or")&&bool(a,n))yield true;
                    Object b=evaluate(n.children.get(1));
                    if(n.value.equals("+")&&(a instanceof String||b instanceof String))yield a.toString()+b.toString();
                    if(n.value.equals("=="))yield a.equals(b);
                    if(n.value.equals("!="))yield !a.equals(b);
                    if(n.value.equals("and")||n.value.equals("or"))yield bool(b,n);
                    BigInteger x=integer(a,n),y=integer(b,n);yield switch(n.value){
                        case "+"->bounded(x.add(y),n);case "-"->bounded(x.subtract(y),n);case "*"->bounded(x.multiply(y),n);
                        case "/"->{if(y.signum()==0)throw unsupported(n,"division by zero");BigInteger[] qr=x.divideAndRemainder(y);if(qr[1].signum()!=0)throw unsupported(n,"non-integer division is not implemented in P2");yield qr[0];}
                        case "%"->{if(y.signum()==0)throw unsupported(n,"division by zero");if(x.signum()<0||y.signum()<0)throw unsupported(n,"negative remainder semantics pending");yield x.remainder(y);}
                        case "**"->{if(y.signum()<0||y.bitLength()>20||y.compareTo(BigInteger.valueOf(4096))>0)throw unsupported(n,"compile-time power budget exceeded");int k=y.intValueExact();if((long)x.bitLength()*k>1_000_000)throw unsupported(n,"compile-time power size budget exceeded");yield bounded(x.pow(k),n);}
                        case "<"->x.compareTo(y)<0;case ">"->x.compareTo(y)>0;case "<="->x.compareTo(y)<=0;case ">="->x.compareTo(y)>=0;
                        default->throw unsupported(n,"unsupported binary operator: "+n.value);
                    };
                }
                default -> throw unsupported(n,"expression is not supported by P2: "+n.tag);
            };
        }
        BigInteger integer(Object o,Node n){if(!(o instanceof BigInteger x))throw unsupported(n,"expected integer");return x;}
        boolean bool(Object o,Node n){if(!(o instanceof Boolean x))throw unsupported(n,"expected boolean");return x;}
        BigInteger bounded(BigInteger x,Node n){if(x.bitLength()>1_000_000)throw unsupported(n,"compile-time value size budget exceeded");return x;}
        Diagnostic unsupported(Node n,String s){return new Diagnostic(n.at,s);}
        String path(Node n){if(n.tag.equals("name"))return n.value;if(n.tag.equals("member"))return path(n.children.get(0))+"."+n.value;throw unsupported(n,"unsupported call target");}
        void statement(Node n){
            if(halted)throw unsupported(n,"statement after halt");
            if(n.tag.equals("program")||n.tag.equals("block")){for(Node st:n.children)statement(st);return;}
            if(n.tag.equals("const")){if(constants.containsKey(n.value))throw unsupported(n,"duplicate constant");constants.put(n.value,evaluate(n.children.get(0)));return;}
            if(n.tag.equals("if")){boolean c=bool(evaluate(n.children.get(0)),n);if(c||n.children.size()>2)statement(n.children.get(c?1:2));return;}
            if(!n.tag.equals("expression")||!n.children.get(0).tag.equals("call"))throw unsupported(n,"P2 native backend supports const, compile-time if, io.print/println and hardware.halt only; parsed but not compiled: "+n.tag);
            Node call=n.children.get(0);String name=path(call.children.get(0));
            switch(name){
                case "io.print","io.println"->{if(call.children.size()!=2)throw unsupported(call,"expected one print argument");print(evaluate(call.children.get(1)).toString());if(name.equals("io.println"))print("\r\n");}
                case "hardware.halt"->{if(call.children.size()!=1)throw unsupported(call,"halt takes no arguments");halt();}
                default->throw unsupported(call,"unsupported freestanding call: "+name);
            }
        }
        byte[] image(Node program){
            // Configure the QEMU virt PL011 at its known platform MMIO address.
            imm(0,UART);writeReg(0x30,0);writeReg(0x44,0x7ff);writeReg(0x24,13);writeReg(0x28,1);writeReg(0x2c,0x70);writeReg(0x30,0x301);
            statement(program);if(!halted)halt();
            ByteBuffer b=ByteBuffer.allocate(code.size()*4).order(ByteOrder.LITTLE_ENDIAN);for(int x:code)b.putInt(x);return b.array();
        }
        static byte[] elf(byte[] payload){
            int off=4096;ByteBuffer b=ByteBuffer.allocate(off+payload.length).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte)0x7f).put((byte)'E').put((byte)'L').put((byte)'F').put((byte)2).put((byte)1).put((byte)1);b.position(16);
            b.putShort((short)2).putShort((short)183).putInt(1).putLong(LOAD).putLong(64).putLong(0).putInt(0).putShort((short)64).putShort((short)56).putShort((short)1).putShort((short)0).putShort((short)0).putShort((short)0);
            b.position(64);b.putInt(1).putInt(5).putLong(off).putLong(LOAD).putLong(LOAD).putLong(payload.length).putLong(payload.length).putLong(4096);
            b.position(off);b.put(payload);return b.array();
        }
        static void tests(){
            byte[] payload=new Arm64().image(parse("const n=2**3\nif (n==8) { io.println(\"Hello\") }"));ByteBuffer b=ByteBuffer.wrap(elf(payload)).order(ByteOrder.LITTLE_ENDIAN);
            eq(b.getInt(0),0x464c457f);eq((int)b.getShort(18),183);eq(b.getLong(24),LOAD);eq(b.getLong(96),(long)payload.length);eq(ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).getInt(payload.length-4),0x17ffffff);
            for(String bad:List.of("x=1","while true { io.println(1) }","io.println(1/2)","io.println(unknown)","io.println(1/0)")){try{new Arm64().image(parse(bad));throw new AssertionError("accepted unsupported program: "+bad);}catch(Diagnostic ok){}}
            System.out.println("P2: ELF structural and explicit rejection tests passed (not an emulator execution)");
        }
    }
    static Node parse(String s){return new Parser(new Lexer(s).run()).program();}
    static void eq(Object a,Object b){if(!Objects.equals(a,b))throw new AssertionError("expected "+b+", got "+a);}
    static void selfTest(){
        eq(parse("a = 1+2*3\n").children.get(0).children.get(1).children.get(1).value,"*");
        eq(parse("a = 2**3**4").children.get(0).children.get(1).children.get(1).value,"**");
        eq(parse("if x>0 { x-- }\nwhile (x>0) { x-- }\nif (x+1)>0 { x-- }").children.size(),3);
        eq(parse("class Counter {\nprivate value = 0\ninit(v) { this.value=v }\nfunc add() { this.value++ }\n}\ncounter=new Counter(1)\nio.println(counter.value)").children.size(),3);
        eq(parse("for (i=0; i<10; i++) { io.println(i) }\nfor x in [1,2,3] { io.println(x) }").children.size(),2);
        eq(parse("a={\"x\": [1, 2, 3]}\ntry { throw new Error(\"oops\") } catch error { io.println(error) }").children.size(),2);
        eq(parse("import \"mod.vir\"\nnamespace n { func add(a,b) { return a+b } }").children.size(),2);
        eq(parse("/* c */\na=0x1f\nb=0.1\nc=1.2e3\n").children.size(),3);
        for(String bad:List.of("if true {", "a=", "a=\"oops", "a=0x", "(a+b)=1", "a=1 b=2", "class if {}")){try{parse(bad);throw new AssertionError("accepted invalid source "+bad);}catch(Diagnostic ok){}}
        System.out.println("P1: 15 parser/lexer cases passed");
        Arm64.tests();
    }
    static void usage(){System.err.println("Usage: virelc --tokens | --ast | --parse <file.vir>; virelc --target arm64-virt <file.vir> -o <kernel.elf>; virelc --self-test");}
    public static void main(String[] args)throws Exception{
        try {if(args.length==1&&args[0].equals("--self-test")){selfTest();return;}if(args.length==5&&args[0].equals("--target")&&args[1].equals("arm64-virt")&&args[3].equals("-o")){String input=Files.readString(Path.of(args[2]),StandardCharsets.UTF_8);byte[] output=Arm64.elf(new Arm64().image(parse(input)));Files.write(Path.of(args[4]),output);System.out.println("AArch64 ELF: "+args[4]+" ("+output.length+" bytes)");return;}if(args.length!=2){usage();System.exit(2);}String s=Files.readString(Path.of(args[1]),StandardCharsets.UTF_8);switch(args[0]){case "--tokens"->new Lexer(s).run().forEach(System.out::println);case "--ast"->System.out.print(parse(s).dump());case "--parse"->{parse(s);System.out.println("Syntax OK: "+args[1]);}default->{usage();System.exit(2);}}}catch(Diagnostic e){System.err.println((args.length>1?args[1]+":":"")+e.getMessage());System.exit(1);}
    }
}
