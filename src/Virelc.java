import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bootstrap compiler. Java 21 source-file launcher; no external Java dependencies. */
public final class Virelc {
    enum Kind { ID, NUMBER, STRING, SYMBOL, SEP, EOF }
    record Tok(Kind kind, String text, int line, int col, String source) {
        Tok(Kind kind,String text,int line,int col){this(kind,text,line,col,"");}
        public String toString() { return kind+"("+text.replace("\n","\\n")+")@"+line+":"+col; }
    }
    static final class Diagnostic extends RuntimeException {
        final boolean located;
        Diagnostic(int line,int col,String msg){super(line+":"+col+": "+msg);located=false;}
        Diagnostic(Tok t,String msg){super((t.source.isEmpty()?"":t.source+":")+t.line+":"+t.col+": "+msg);located=!t.source.isEmpty();}
    }
    record Fraction(BigInteger numerator,BigInteger denominator){
        @Override public String toString(){return numerator+"/"+denominator;}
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
            if(match("class")){String name=id().text;List<Node> a=new ArrayList<>();if(match("extends")){Tok p=id();String base=p.text;while(match("."))base+="."+id().text;a.add(n("base",base,p));}nl();a.add(block());return list("class",name,t,a);}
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
            else if(t.text.equals("new")){String c=id().text;while(match("."))c+="."+id().text;List<Node> args=arguments();a=list("new",c,t,args);}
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
        boolean numeric(Object v){return v instanceof BigInteger||v instanceof Fraction;}
        Fraction parts(Object v,Node n){
            if(v instanceof BigInteger x)return new Fraction(x,BigInteger.ONE);
            if(v instanceof Fraction x)return x;
            throw unsupported(n,"expected number");
        }
        Object exact(BigInteger a,BigInteger b,Node n){
            if(b.signum()==0)throw unsupported(n,"division by zero");
            if(b.signum()<0){a=a.negate();b=b.negate();}
            if(a.signum()==0)return BigInteger.ZERO;
            BigInteger gcd=a.gcd(b);a=bounded(a.divide(gcd),n);b=bounded(b.divide(gcd),n);
            return b.equals(BigInteger.ONE)?a:new Fraction(a,b);
        }
        Object parseNumber(Node n){
            try{
                String v=n.value;
                if(v.startsWith("0x")||v.startsWith("0X"))return bounded(new BigInteger(v.substring(2),16),n);
                if(v.indexOf('/')>=0){String[] p=v.split("/",-1);return exact(new BigInteger(p[0]),new BigInteger(p[1]),n);}
                if(v.indexOf('.')<0&&v.indexOf('e')<0&&v.indexOf('E')<0)return bounded(new BigInteger(v),n);
                BigDecimal d=new BigDecimal(v);long scale=d.scale();
                if(Math.abs(scale)>300000||d.unscaledValue().bitLength()>1000000)throw unsupported(n,"decimal literal exceeds compile-time size budget");
                BigInteger unscaled=d.unscaledValue();
                return scale>=0?exact(unscaled,BigInteger.TEN.pow((int)scale),n):bounded(unscaled.multiply(BigInteger.TEN.pow((int)-scale)),n);
            }catch(NumberFormatException e){throw unsupported(n,"invalid exact numeric literal");}
        }
        Object negate(Object v,Node n){Fraction x=parts(v,n);return exact(x.numerator.negate(),x.denominator,n);}
        Object evaluate(Node n){
            return switch(n.tag){
                case "number" -> parseNumber(n);
                case "string" -> n.value;
                case "boolean" -> Boolean.valueOf(n.value);
                case "name" -> {if(!constants.containsKey(n.value))throw unsupported(n,"unknown compile-time constant: "+n.value);yield constants.get(n.value);}
                case "unary" -> {Object a=evaluate(n.children.get(0));yield switch(n.value){case "+"->{parts(a,n);yield a;}case "-"->negate(a,n);case "~"->bounded(integer(a,n).not(),n);case "!","not"->!bool(a,n);default->throw unsupported(n,"unsupported unary operation: "+n.value);};}
                case "binary" -> {
                    Object a=evaluate(n.children.get(0));
                    if(n.value.equals("and")&&!bool(a,n))yield false;
                    if(n.value.equals("or")&&bool(a,n))yield true;
                    Object b=evaluate(n.children.get(1));
                    if(n.value.equals("+")&&(a instanceof String||b instanceof String))yield a.toString()+b.toString();
                    if(n.value.equals("==")||n.value.equals("!=")){if(a.getClass()!=b.getClass()&&!(numeric(a)&&numeric(b)))throw unsupported(n,"equality requires matching types");yield n.value.equals("==")==a.equals(b);}
                    if(n.value.equals("and")||n.value.equals("or"))yield bool(b,n);
                    Fraction x=parts(a,n),y=parts(b,n);
                    BigInteger p=x.numerator,q=x.denominator,r=y.numerator,t=y.denominator;
                    yield switch(n.value){
                        case "+"->exact(p.multiply(t).add(r.multiply(q)),q.multiply(t),n);
                        case "-"->exact(p.multiply(t).subtract(r.multiply(q)),q.multiply(t),n);
                        case "*"->exact(p.multiply(r),q.multiply(t),n);
                        case "/"->exact(p.multiply(t),q.multiply(r),n);
                        case "&"->bounded(integer(a,n).and(integer(b,n)),n);case "|"->bounded(integer(a,n).or(integer(b,n)),n);case "^"->bounded(integer(a,n).xor(integer(b,n)),n);
                        case "<<",">>"->{BigInteger v=integer(a,n),k=integer(b,n);if(k.signum()<0)throw unsupported(n,"negative shift");if(k.compareTo(BigInteger.valueOf(1000000))>0){if(n.value.equals(">>"))yield v.signum()<0?BigInteger.valueOf(-1):BigInteger.ZERO;if(v.signum()==0)yield BigInteger.ZERO;throw unsupported(n,"compile-time shift size budget exceeded");}int count=k.intValueExact();if(n.value.equals("<<")&&(long)v.bitLength()+count>1000000)throw unsupported(n,"compile-time shift size budget exceeded");yield bounded(n.value.equals("<<")?v.shiftLeft(count):v.shiftRight(count),n);}
                        case "%"->{BigInteger m=integer(a,n),k=integer(b,n);if(k.signum()==0)throw unsupported(n,"division by zero");if(m.signum()<0||k.signum()<0)throw unsupported(n,"negative remainder semantics pending");yield m.remainder(k);}
                        case "**"->{BigInteger exp=integer(b,n);if(exp.abs().compareTo(BigInteger.valueOf(4096))>0)throw unsupported(n,"compile-time power budget exceeded");int k=exp.abs().intValueExact();if((long)Math.max(p.bitLength(),q.bitLength())*k>1000000)throw unsupported(n,"compile-time power size budget exceeded");yield exp.signum()<0?exact(q.pow(k),p.pow(k),n):exact(p.pow(k),q.pow(k),n);}
                        case "<"->p.multiply(t).compareTo(r.multiply(q))<0;case ">"->p.multiply(t).compareTo(r.multiply(q))>0;case "<="->p.multiply(t).compareTo(r.multiply(q))<=0;case ">="->p.multiply(t).compareTo(r.multiply(q))>=0;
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
            for(String bad:List.of("x=1","while true { io.println(1) }","io.println(unknown)","io.println(1/0)")){try{new Arm64().image(parse(bad));throw new AssertionError("accepted unsupported program: "+bad);}catch(Diagnostic ok){}}
            new Arm64().image(parse("io.println(1/2); io.println(0.1+0.2==0.3)"));
            System.out.println("P2: ELF structural and explicit rejection tests passed (not an emulator execution)");
        }
    }
    /** Freestanding, checked native runtime backend. */
    static final class RuntimeArm64 {
        static final long STACK_TOP=0x41000000L, STACK_BOTTOM=0x40f00000L, HEAP_START=0x42000000L, HEAP_END=0x43000000L;
        static final long BITMAP_START=0x43000000L, MARK_START=0x44000000L, MARK_END=0x44800000L;
        final long heapEnd,bitmapEnd;
        final Set<String> hardware;
        boolean mmuEnabled=false;
        String mmuProbe="";
        static final long PT_ROOT=0x45000000L, PT_LOW=PT_ROOT+4096,PT_RAM=PT_ROOT+8192,PT_UART=PT_ROOT+12288,PT_STACK=PT_ROOT+16384;
        final int optLevel;
        long optBudget;
        int ruleHits,foldHits,dagHits;
        record RuleKey(String operator,long rhs){}
        enum Rewrite { IDENTITY,SQUARE }
        // Rule index matches the operator and literal slot, independently of source location.
        static final Map<RuleKey,Rewrite> RULES=Map.of(
            new RuleKey("+",0),Rewrite.IDENTITY,new RuleKey("-",0),Rewrite.IDENTITY,
            new RuleKey("*",1),Rewrite.IDENTITY,new RuleKey("/",1),Rewrite.IDENTITY,
            new RuleKey("**",1),Rewrite.IDENTITY,new RuleKey("**",2),Rewrite.SQUARE);
        record FoldKey(String op,long value,int left,int right){}
        record Fold(int id,long value){}
        final Map<FoldKey,Fold> foldDag=new HashMap<>();
        final IdentityHashMap<Node,Optional<Fold>> folds=new IdentityHashMap<>();
        boolean optStep(){if(optBudget==0)return false;optBudget--;return true;}
        Long compactLiteral(Node n){
            if(!n.tag.equals("number")||n.value.length()>24)return null;
            // Avoid even attempting expensive exponent/decimal parsing in optional analysis.
            String v=n.value;
            try{BigInteger b;if(v.startsWith("0x")||v.startsWith("0X"))b=new BigInteger(v.substring(2),16);else if(v.chars().allMatch(c->c>='0'&&c<='9'))b=new BigInteger(v);else return null;if(b.bitLength()<=62)return b.longValue();}catch(NumberFormatException ignored){}
            return null;
        }
        Fold intern(FoldKey key,long value){
            Fold old=foldDag.get(key);if(old!=null){dagHits++;return old;}
            Fold f=new Fold(foldDag.size()+1,value);foldDag.put(key,f);return f;
        }
        Fold fold(Node n,int depth){
            Optional<Fold> cached=folds.get(n);if(cached!=null)return cached.orElse(null);
            if(depth>=64||!optStep())return null;
            Fold result=null;Long literal=compactLiteral(n);
            if(literal!=null)result=intern(new FoldKey("literal",literal,0,0),literal);
            else if(n.tag.equals("binary")&&Set.of("+","-","*").contains(n.value)){
                Fold l=fold(n.children.get(0),depth+1),r=fold(n.children.get(1),depth+1);
                if(l!=null&&r!=null)try{
                    long v=switch(n.value){case "+"->Math.addExact(l.value,r.value);case "-"->Math.subtractExact(l.value,r.value);default->Math.multiplyExact(l.value,r.value);};
                    if(v>=-(1L<<62)&&v<(1L<<62))result=intern(new FoldKey(n.value,0,l.id,r.id),v);
                }catch(ArithmeticException ignored){}
            }
            folds.put(n,Optional.ofNullable(result));return result;
        }
        RuntimeArm64(){this(HEAP_END-HEAP_START);}
        RuntimeArm64(long bytes){this(bytes,Set.of());}
        RuntimeArm64(long bytes,Set<String> hardware){this(bytes,hardware,2,100000);}
        RuntimeArm64(long bytes,Set<String> hardware,int optLevel,long optBudget){
            this.hardware=Set.copyOf(hardware);this.optLevel=optLevel;this.optBudget=optBudget;
            if(bytes<1024||bytes>HEAP_END-HEAP_START||bytes%8!=0)throw new IllegalArgumentException("heap budget must be 1024..16777216 bytes, divisible by 8");
            heapEnd=HEAP_START+bytes;bitmapEnd=BITMAP_START+((bytes+511)/512)*8;
        }
        static final int FRAME=1024, EQ=0, NE=1, HS=2, LO=3, MI=4, VS=6, HI=8, GE=10, LT=11, GT=12, LE=13;
        static final class Ty {
            static final Ty INT=new Ty("INT",null),BOOL=new Ty("BOOL",null),ARRAY=new Ty("ARRAY",null,INT),STRING=new Ty("STRING",null),MEMORY=new Ty("MemoryRegion",null),UART=new Ty("UART",null),REGISTER=new Ty("HardwareRegister",null),VOID=new Ty("VOID",null),UNKNOWN=new Ty("UNKNOWN",null);
            final String label;final Klass klass;final Ty element,mapValue;final String functionKey;
            Ty(String l,Klass k){this(l,k,null);}
            Ty(String l,Klass k,Ty e){this(l,k,e,null);}
            Ty(String l,Klass k,Ty e,Ty m){this(l,k,e,m,null);}
            Ty(String l,Klass k,Ty e,Ty m,String f){label=l;klass=k;element=e;mapValue=m;functionKey=f;}
            public String toString(){return label;}
        }
        final Map<String,Ty> functionTypes=new LinkedHashMap<>();
        final Map<String,Integer> functionIds=new LinkedHashMap<>();
        Ty functionType(String key,Node at){if(!functions.containsKey(key)||functions.get(key).owner!=null)throw error(at,"unknown named function reference "+key);return functionTypes.computeIfAbsent(key,k->new Ty("FUNCTION("+functionName(k)+")",null,null,null,k));}
        String functionName(String key){return key.substring(key.lastIndexOf('$')+1,key.lastIndexOf('/'));}
        Ty functionValue(Node n){Ty t=functionType(n.value,n);numberLiteral(functionIds.computeIfAbsent(n.value,k->functionIds.size()+1));return t;}
        final Map<Ty,Ty> arrayTypes=new LinkedHashMap<>(),mapTypes=new LinkedHashMap<>();
        final Map<Ty,String> arrayPrintLabels=new LinkedHashMap<>(),arrayEqLabels=new LinkedHashMap<>(),mapPrintLabels=new LinkedHashMap<>(),mapEqLabels=new LinkedHashMap<>();
        Ty arrayOf(Ty e,Node n){
            if(e==Ty.UNKNOWN)return Ty.UNKNOWN;requireValue(e,n);if(e==Ty.INT)return Ty.ARRAY;
            collectionDepth(e,n);
            return arrayTypes.computeIfAbsent(e,t->new Ty("ARRAY<"+t+">",null,t));
        }
        void collectionDepth(Ty e,Node n){int depth=1;for(Ty t=e;t.element!=null||t.mapValue!=null;t=t.element!=null?t.element:t.mapValue)if(++depth>32)throw error(n,"collection type nesting budget exceeded");}
        Ty mapOf(Ty v,Node n){if(v==Ty.UNKNOWN)return Ty.UNKNOWN;requireValue(v,n);collectionDepth(v,n);return mapTypes.computeIfAbsent(v,t->new Ty("MAP<"+t+">",null,null,t));}
        Ty mapValue(Ty t,Node n){if(t==Ty.UNKNOWN)return Ty.UNKNOWN;if(t.mapValue==null)throw error(n,"expected MAP, found "+t);return t.mapValue;}
        Ty indexType(Ty t,Node n){return t.mapValue!=null?t.mapValue:elementType(t,n);}
        Ty elementType(Ty seq,Node n){if(seq==Ty.UNKNOWN)return Ty.UNKNOWN;if(seq==Ty.STRING||seq.mapValue!=null)return Ty.STRING;if(seq.element==null)throw error(n,"expected ARRAY or STRING, found "+seq);return seq.element;}
        Ty arrayElement(Ty first,Ty next,Node n){
            if(first==null)return next;if(first==Ty.UNKNOWN||next==Ty.UNKNOWN)return Ty.UNKNOWN;
            require(next,first,n);return first;
        }
        String equalLabel(Ty t){if(t.mapValue!=null)return mapEqLabels.computeIfAbsent(t,k->fresh("map_eq"));return t.element==null||t.element==Ty.BOOL||t.element.functionKey!=null||capability(t.element)||t.element.klass!=null?"array_equal":arrayEqLabels.computeIfAbsent(t,k->fresh("typed_eq"));}
        String arrayPrintLabel(Ty t){if(t.mapValue!=null)return mapPrintLabels.computeIfAbsent(t,k->fresh("map_print"));return t==Ty.ARRAY?"print_object_array":arrayPrintLabels.computeIfAbsent(t,k->fresh("typed_print"));}
        record Field(String name,Node initial,Ty type,int offset,boolean exported,Klass owner){}
        record Method(String name,String key,Function function,boolean exported){}
        static final class Klass {
            final String key,name,printLabel,printBody;final Ty type;final Node node;final int id;Klass base;
            final Map<String,Field> fields=new LinkedHashMap<>();
            final Map<String,Method> methods=new LinkedHashMap<>();
            Klass(Node n,String label,int id){node=n;key=n.value;name=key.substring(key.lastIndexOf('$')+1);printLabel=label;printBody=label+"_body";this.id=id;type=new Ty("OBJECT("+name+")",this);}
        }
        final Map<String,Klass> classes=new LinkedHashMap<>();Klass currentClass;
        static final Map<String,Integer> STRING_BUILTINS=Map.of("string",1,"string.length",1,"string.codePointAt",2,"string.fromCodePoint",1,"string.slice",3,"string.indexOf",2,"string.contains",2);
        static final Map<String,Integer> MAP_BUILTINS=Map.of("map.get",2,"map.put",3,"map.remove",2,"map.contains",2,"map.keys",1,"map.values",1,"map.merge",2,"map.empty",1);
        static final Map<String,Integer> IO_BUILTINS=Map.of("io.readKey",0,"io.readLine",0,"io.read",1,"io.write",1);
        static final long LINE_CR_PENDING=STACK_TOP-8;
        static final Map<String,Integer> TEXT_BUILTINS=Map.of("string.split",2,"string.join",2,"string.replace",3,"string.trim",1,"string.upper",1,"string.lower",1,"string.encode",1,"string.decode",1);
        boolean needsCaseTables;
        static final Map<String,Integer> ARRAY_BUILTINS=Map.ofEntries(Map.entry("array.append",2),Map.entry("array.insert",3),Map.entry("array.remove",2),Map.entry("array.slice",3),Map.entry("array.concat",2),Map.entry("array.reverse",1),Map.entry("array.contains",2),Map.entry("array.indexOf",2),Map.entry("array.sort",1),Map.entry("array.map",2),Map.entry("array.filter",2));
        record CallbackKey(Unit unit,boolean filter){}
        final Map<CallbackKey,String> callbackLabels=new LinkedHashMap<>();
        boolean callbackBuiltin(String name){return name.equals("array.map")||name.equals("array.filter");}
        Ty callbackResult(String name,Ty source,Ty result,Node n){if(result==Ty.UNKNOWN)return Ty.UNKNOWN;if(name.equals("array.filter")){require(result,Ty.BOOL,n);return source;}requireValue(result,n);return arrayOf(result,n);}
        final Map<Ty,String> arrayFindLabels=new LinkedHashMap<>();
        static final Map<String,Integer> CORE_BUILTINS=Map.ofEntries(
            Map.entry("number",1),Map.entry("boolean",1),Map.entry("type",1),Map.entry("is",2),Map.entry("assert",1),
            Map.entry("math.abs",1),Map.entry("math.min",2),Map.entry("math.max",2),Map.entry("math.floor",1),Map.entry("math.ceil",1),Map.entry("math.round",1),Map.entry("math.pow",2),Map.entry("math.gcd",2),Map.entry("math.lcm",2),Map.entry("math.sum",1),Map.entry("math.sqrt",1));
        static final Set<String> CAP_BUILTINS=Set.of("Memory.allocate","Memory.sizeOf","Memory.pageSize","device.get","hardware.register");
        static boolean capability(Ty t){return t==Ty.MEMORY||t==Ty.UART||t==Ty.REGISTER;}
        record Fix(int index,String label,int bits){}
        record Function(Node node,List<Node> params,Klass owner,boolean constructor){}
        record Signature(String name,List<Ty> args){Signature{args=List.copyOf(args);}}
        // A specialization is a concrete argument shape. Its return type is solved by
        // a dependency worklist, not by executing the user program.
        static final class Unit {
            final Function function;final List<Ty> args;final String label;final Node body;
            final Set<Unit> users=new LinkedHashSet<>();
            Ty result=Ty.UNKNOWN;
            Unit(Function f,List<Ty> a,String l,Node b){function=f;args=List.copyOf(a);label=l;body=b;}
        }
        final Map<Signature,Unit> units=new LinkedHashMap<>();
        final ArrayDeque<Unit> pending=new ArrayDeque<>();final Set<Unit> queued=new HashSet<>();
        int inferenceBudget=500_000;
        Ty expectedReturn;
        record Loop(String exit,String next){}
        final Arm64 a=new Arm64(); final Map<String,Integer> labels=new LinkedHashMap<>(); final List<Fix> fixes=new ArrayList<>();
        final Map<String,Function> functions=new LinkedHashMap<>(); final Map<String,Object> consts=a.constants;
        final ArrayDeque<Loop> loops=new ArrayDeque<>();
        Map<String,Integer> slots;Map<String,Ty> types; Set<String> assigned; String returnLabel; int serial;
        String fresh(String p){return p+"_"+serial++;}
        void emit(int v){a.emit(v);} void imm(int d,long v){a.imm(d,v);}
        void label(String l){if(labels.putIfAbsent(l,a.code.size())!=null)throw new IllegalStateException("duplicate label "+l);}
        void branch(String l){fix(l,26,0x14000000);} void call(String l){fix(l,26,0x94000000);} void bc(int c,String l){fix(l,19,0x54000000|c);}
        void fix(String l,int bits,int base){fixes.add(new Fix(a.code.size(),l,bits));emit(base);}
        void resolve(){for(Fix f:fixes){Integer dst=labels.get(f.label);if(dst==null)throw new IllegalStateException("unresolved label "+f.label);int delta=dst-f.index, limit=1<<(f.bits-1);if(delta < -limit||delta>=limit)throw new IllegalStateException("branch out of range");a.code.set(f.index,a.code.get(f.index)|((delta&((1<<f.bits)-1))<<(f.bits==19?5:0)));}}
        void addi(int d,int n,int x){if(x<0||x>4095)throw new IllegalArgumentException("ADD immediate out of range");emit(0x91000000|(x<<10)|(n<<5)|d);} void subi(int d,int n,int x){if(x<0||x>4095)throw new IllegalArgumentException("SUB immediate out of range");emit(0xd1000000|(x<<10)|(n<<5)|d);}
        void mov(int d,int n){addi(d,n,0);} // ADD immediate aliases MOV; supports SP
        void st(int r,int base,int offset){emit(0xf9000000|((offset/8)<<10)|(base<<5)|r);}
        void ld(int r,int base,int offset){emit(0xf9400000|((offset/8)<<10)|(base<<5)|r);}
        void madd(int d,int n,int m,int add){emit(0x9b000000|(m<<16)|(add<<10)|(n<<5)|d);}
        void msub(int d,int n,int m,int add){emit(0x9b008000|(m<<16)|(add<<10)|(n<<5)|d);}
        void udiv(int d,int n,int m){emit(0x9ac00800|(m<<16)|(n<<5)|d);}
        void sub(int d,int n,int m){emit(0xcb000000|(m<<16)|(n<<5)|d);}
        void add(int d,int n,int m){emit(0x8b000000|(m<<16)|(n<<5)|d);}
        void andReg(int d,int n,int m){emit(0x8a000000|(m<<16)|(n<<5)|d);}
        void orReg(int d,int n,int m){emit(0xaa000000|(m<<16)|(n<<5)|d);}
        void lslv(int d,int n,int m){emit(0x9ac02000|(m<<16)|(n<<5)|d);}
        void cmp(int l,int r){emit(0xeb00001f|(r<<16)|(l<<5));}
        void zeroCmp(int r){emit(0xf100001f|(r<<5));} void cset(int d,int condition){emit(0x9a9f07e0|((condition^1)<<12)|d);}
        void checkStack(){imm(16,STACK_BOTTOM);mov(17,31);cmp(17,16);bc(LO,"trap");}
        void push(int r){subi(31,31,16);checkStack();st(r,31,0);} void pop(int r){ld(r,31,0);addi(31,31,16);}
        void prologue(){subi(31,31,16);checkStack();st(29,31,0);st(30,31,8);subi(31,31,FRAME);checkStack();mov(29,31);}
        void epilogue(){mov(31,29);addi(31,31,FRAME);ld(29,31,0);ld(30,31,8);addi(31,31,16);emit(0xd65f03c0);}
        Diagnostic error(Node n,String msg){return new Diagnostic(n.at,msg);}
        boolean subtype(Klass child,Klass parent){for(Klass k=child;k!=null;k=k.base)if(k==parent)return true;return false;}
        boolean assignable(Ty got,Ty expected){return got==expected||(got.klass!=null&&expected.klass!=null&&subtype(got.klass,expected.klass));}
        void require(Ty got,Ty expected,Node n){if(!assignable(got,expected))throw error(n,"expected "+expected+", found "+got);}
        void requireValue(Ty t,Node n){if(t==Ty.VOID||t==Ty.UNKNOWN)throw error(n,"expression does not produce a resolved value");}
        int slot(String name,Node n){Integer old=slots.get(name);if(old!=null)return old;if(slots.size()>=FRAME/8)throw error(n,"bootstrap frame slot budget exceeded");int next=slots.size()*8;slots.put(name,next);return next;}
        void reset(String ret){expectedReturn=null;currentClass=null;slots=new LinkedHashMap<>();types=new LinkedHashMap<>();assigned=new LinkedHashSet<>();returnLabel=ret;loops.clear();}
        void bind(String name,Ty t,Node n){if(name.equals("this"))throw error(n,"cannot rebind this");requireValue(t,n);if(consts.containsKey(name))throw error(n,"cannot assign to constant "+name);Ty prev=types.putIfAbsent(name,t);if(prev!=null&&!assignable(t,prev))throw error(n,"inconsistent type for "+name);st(0,29,slot(name,n));assigned.add(name);}
        Ty load(String name,Node n){if(!assigned.contains(name))throw error(n,"variable not definitely assigned: "+name);ld(0,29,slot(name,n));return types.get(name);}
        void numberLiteral(long x){if(x>=-(1L<<62)&&x<(1L<<62))imm(0,(x<<1)|1);else{imm(0,x);call("num_encode");}}
        void numberLiteral(BigInteger x,Node n){
            try{numberLiteral(x.longValueExact());return;}catch(ArithmeticException ignored){}
            BigInteger mag=x.abs();int limbs=(mag.bitLength()+31)/32;
            if(limbs>(heapEnd-HEAP_START)/8-4)throw error(n,"integer literal exceeds configured heap capacity");
            imm(0,limbs+1L);call("alloc_array");imm(1,x.signum());st(1,0,0);imm(1,limbs);st(1,0,8);
            byte[] bytes=mag.toByteArray();
            for(int i=0;i<limbs;i++){long word=0;for(int j=0;j<4;j++){int at=bytes.length-1-4*i-j;if(at>=0)word|=(bytes[at]&255L)<<(8*j);}imm(1,word);imm(2,16+8L*i);add(2,0,2);st(1,2,0);}
        }
        Ty value(Object v,Node n){if(v instanceof BigInteger x){numberLiteral(x,n);return Ty.INT;}if(v instanceof Fraction f){numberLiteral(f.numerator,n);push(0);numberLiteral(f.denominator,n);push(0);imm(0,2);call("alloc_array");pop(2);pop(1);st(31,0,0);st(1,0,8);st(2,0,16);return Ty.INT;}if(v instanceof Boolean q){imm(0,q?1:0);return Ty.BOOL;}if(v instanceof String str){stringLiteral(str,n);return Ty.STRING;}throw error(n,"runtime object not implemented");}
        Ty expr(Node n){return switch(n.tag){
            case "number" -> value(a.evaluate(n),n);
            case "boolean" -> value(Boolean.valueOf(n.value),n);
            case "string" -> value(n.value,n);
            case "name" -> consts.containsKey(n.value)?value(consts.get(n.value),n):load(n.value,n);
            case "funcref" -> functionValue(n);
            case "valuecall" -> invokeValue(n);
            case "call" -> invoke(n);
            case "methodcall" -> invokeMethod(n);
            case "supercall","supermethod" -> invokeSuper(n);
            case "new" -> newObject(n);
            case "member","supermember" -> member(n);
            case "array" -> array(n);
            case "map" -> mapLiteral(n);
            case "index" -> index(n);
            case "postfix","unary" -> unary(n);
            case "binary" -> binary(n);
            default -> throw error(n,"runtime expression not implemented: "+n.tag);
        };}
        Klass klass(Ty t,Node n){if(t.klass==null)throw error(n,"expected object, found "+t);return t.klass;}
        Klass namedClass(Node n){Klass k=classes.get(n.value);if(k==null)throw error(n,"unknown class: "+n.value);return k;}
        Field field(Klass k,String name,Klass caller,Node n){
            Field f=k.fields.get(name);if(f==null)throw error(n,"unknown field "+k.name+"."+name);
            if(!f.exported&&caller!=f.owner)throw error(n,"private field "+f.owner.name+"."+name);return f;
        }
        Method method(Klass k,String name,int arity,Klass caller,Node n){
            Method m=k.methods.get(name+"/"+arity);
            if(m==null)throw error(n,"unknown method "+k.name+"."+name+"/"+arity);
            if(!m.exported&&caller!=m.function.owner)throw error(n,"private method "+m.function.owner.name+"."+name);return m;
        }
        void alive(int reg){ld(17,reg,0);zeroCmp(17);bc(EQ,"object_trap");}
        Klass superBase(Klass caller,Node n){if(caller==null||caller.base==null)throw error(n,"super requires a derived class method");return caller.base;}
        Klass fieldClass(Node n,Klass receiver,Klass caller){return n.tag.equals("supermember")?superBase(caller,n):receiver;}
        Ty member(Node n){Klass k=klass(expr(n.children.get(0)),n);Field f=field(fieldClass(n,k,currentClass),n.value,currentClass,n);alive(0);ld(0,0,f.offset);return f.type;}
        void fieldAssign(Node n,Node l,Node r){
            Klass k=klass(expr(l.children.get(0)),l);Field f=field(fieldClass(l,k,currentClass),l.value,currentClass,l);alive(0);push(0);Ty t;
            if(n.value.equals("="))t=expr(r);
            else{ld(0,0,f.offset);push(0);Ty rhs=expr(r);pop(1);t=bop(n.value.substring(0,1),f.type,rhs,n);}
            require(t,f.type,n);pop(1);alive(1);st(0,1,f.offset);
        }
        Ty fieldIncrement(Node n,Node l){
            Klass k=klass(expr(l.children.get(0)),l);Field f=field(fieldClass(l,k,currentClass),l.value,currentClass,l);require(f.type,Ty.INT,n);alive(0);push(0);ld(0,0,f.offset);
            boolean post=n.tag.equals("postfix");if(post)push(0);
            mov(1,0);numberLiteral(1);bop(n.value.equals("++")?"+":"-",Ty.INT,Ty.INT,n);
            ld(1,31,post?16:0);alive(1);st(0,1,f.offset);if(post)pop(0);addi(31,31,16);return Ty.INT;
        }
        Ty newObject(Node n){
            Klass k=namedClass(n);int count=n.children.size();Method init=k.methods.get("init/"+count);
            if(init==null&&(count!=0||k.methods.keySet().stream().anyMatch(x->x.startsWith("init/"))))throw error(n,"no matching constructor for "+k.name);
            if(init!=null&&!init.exported&&currentClass!=k)throw error(n,"private constructor "+k.name);
            List<Ty> args=new ArrayList<>();args.add(k.type);
            for(Node a:n.children){Ty t=expr(a);requireValue(t,a);args.add(t);push(0);}
            imm(0,k.fields.size()+1);call("alloc_array");imm(1,1);st(1,0,0);imm(1,k.id);st(1,0,8);push(0);
            Klass caller=currentClass;
            for(Field f:k.fields.values()){currentClass=f.owner;require(expr(f.initial),f.type,f.initial);ld(1,31,0);st(0,1,f.offset);}
            currentClass=caller;
            pop(0);for(int i=count;i>=1;i--)pop(i);
            if(init!=null){Unit u=units.get(new Signature(init.key,args));if(u==null||u.result!=Ty.VOID)throw error(n,"unresolved or non-void constructor");push(0);call(u.label);pop(0);}
            return k.type;
        }
        List<Klass> descendants(Klass k){return classes.values().stream().filter(x->subtype(x,k)).toList();}
        List<Ty> receiverArgs(Method m,List<Ty> args){List<Ty> out=new ArrayList<>(args);out.set(0,m.function.owner.type);return out;}
        Unit methodUnit(Method m,List<Ty> args,Node n){
            Unit u=units.get(new Signature(m.key,receiverArgs(m,args)));if(u==null||u.result==Ty.UNKNOWN)throw error(n,"unresolved method specialization");return u;
        }
        void dispatchType(Klass k,Node n){
            String done=fresh("type_end");List<Klass> candidates=descendants(k);List<String> cases=new ArrayList<>();
            ld(16,0,8);for(Klass c:candidates){String l=fresh("type_case");cases.add(l);imm(17,c.id);cmp(16,17);bc(EQ,l);}
            branch("object_trap");
            for(int i=0;i<cases.size();i++){label(cases.get(i));stringLiteral(candidates.get(i).name,n);branch(done);}label(done);
        }
        Ty invokeMethod(Node n){
            int count=n.children.size()-1;Ty receiver=expr(n.children.get(0));if(capability(receiver))return capMethod(n,receiver);Klass k=klass(receiver,n);
            if(Set.of("destroy","exists","type").contains(n.value)){
                if(count!=0)throw error(n,"object lifecycle method takes no arguments");
                switch(n.value){
                    case "destroy"->{imm(1,0);st(1,0,0);return Ty.VOID;}
                    case "exists"->{ld(0,0,0);zeroCmp(0);cset(0,NE);return Ty.BOOL;}
                    default->{dispatchType(k,n);return Ty.STRING;}
                }
            }
            if(n.value.equals("init"))throw error(n,"constructor can only be invoked by new");
            Method m=method(k,n.value,count,currentClass,n);alive(0);push(0);
            List<Ty> args=new ArrayList<>();args.add(k.type);
            for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            for(int i=count;i>=0;i--)pop(i);alive(0);
            Unit base=methodUnit(m,args,n);
            if(!m.exported){call(base.label);return base.result;}
            // Closed-world dispatch uses the actual class tag.
            List<Klass> candidates=descendants(k);List<Unit> targets=new ArrayList<>();List<String> cases=new ArrayList<>();
            for(Klass c:candidates){Unit u=methodUnit(method(c,n.value,count,currentClass,n),args,n);if(!assignable(u.result,base.result))throw error(n,"incompatible override return type");targets.add(u);cases.add(fresh("dispatch_case"));}
            String done=fresh("dispatch_end");ld(16,0,8);
            for(int i=0;i<cases.size();i++){imm(17,candidates.get(i).id);cmp(16,17);bc(EQ,cases.get(i));}
            branch("object_trap");
            for(int i=0;i<cases.size();i++){label(cases.get(i));call(targets.get(i).label);branch(done);}label(done);return base.result;
        }
        Method superTarget(Klass caller,Node n,int count){
            Klass base=superBase(caller,n);
            if(n.tag.equals("supercall")){
                Method m=base.methods.get("init/"+count);
                if(m==null){if(count!=0||base.methods.keySet().stream().anyMatch(x->x.startsWith("init/")))throw error(n,"no matching base constructor");return null;}
                if(!m.exported)throw error(n,"private base constructor");return m;
            }
            return method(base,n.value,count,caller,n);
        }
        Ty invokeSuper(Node n){
            int count=n.children.size()-1;Method m=superTarget(currentClass,n,count);
            Ty receiver=expr(n.children.get(0));alive(0);push(0);List<Ty> args=new ArrayList<>();args.add(receiver);
            for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            for(int i=count;i>=0;i--)pop(i);alive(0);
            if(m==null)return Ty.VOID;Unit u=methodUnit(m,args,n);call(u.label);return u.result;
        }
        void capArity(Node n,String name,int count){
            boolean ok=switch(name){case "Memory.allocate"->count==1||count==2;case "Memory.sizeOf","device.get","hardware.register"->count==1;case "Memory.pageSize"->count==0;default->false;};
            if(!ok)throw error(n,"wrong argument count for "+name);
        }
        void checkKnown(Ty got,Ty expected,Node n){if(got!=Ty.UNKNOWN)require(got,expected,n);}
        int deviceId(Node n,String name){
            Node arg=n.children.get(1);
            if(!arg.tag.equals("string"))throw error(n,"hardware capability name must be a literal");
            int id=switch(name){
                case "device.get"->arg.value.equals("uart0")?0:-1;
                case "hardware.register"->switch(arg.value){case "CNTVCT_EL0"->1;case "CNTFRQ_EL0"->2;default->-1;};
                default->-1;
            };
            if(id<0)throw error(n,"unknown or forbidden hardware capability "+arg.value);
            if(!hardware.contains(id==0?"uart0":"counter"))throw error(n,"hardware capability requires explicit --allow-hardware permission");
            return id;
        }
        Ty capCallType(Node n,String name,List<Ty> args){
            capArity(n,name,args.size());
            if(name.equals("device.get")||name.equals("hardware.register")){deviceId(n,name);return name.equals("device.get")?Ty.UART:Ty.REGISTER;}
            if(name.equals("Memory.allocate")){for(Ty t:args)checkKnown(t,Ty.INT,n);return Ty.MEMORY;}
            if(name.equals("Memory.sizeOf"))checkKnown(args.get(0),Ty.MEMORY,n);
            return Ty.INT;
        }
        Ty capCall(Node n,String name){
            int count=n.children.size()-1;capArity(n,name,count);if(name.equals("device.get")||name.equals("hardware.register")){imm(0,deviceId(n,name));call("device_get");return name.equals("device.get")?Ty.UART:Ty.REGISTER;}List<Ty> args=new ArrayList<>();
            for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            Ty result=capCallType(n,name,args);for(int i=count-1;i>=0;i--)pop(i);
            switch(name){
                case "Memory.allocate"->{if(count==1)imm(1,17);call("region_alloc");}
                case "Memory.sizeOf"->call("region_size");
                case "Memory.pageSize"->numberLiteral(4096);
            }return result;
        }
        Ty capMethodType(Node n,Ty recv,List<Ty> args){
            int count=args.size();
            if(recv!=Ty.MEMORY){
                Ty result=switch(n.value){case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;case "type"->Ty.STRING;case "read"->Ty.INT;case "readable"->{if(recv!=Ty.UART)throw error(n,"readable requires UART");yield Ty.BOOL;}case "receive"->{if(recv!=Ty.UART)throw error(n,"receive requires UART");yield Ty.INT;}case "write"->{if(recv!=Ty.UART)throw error(n,"register is read only");yield Ty.VOID;}default->throw error(n,"unknown hardware method "+n.value);};
                int expected=switch(n.value){case "read"->recv==Ty.UART?1:0;case "write"->2;default->0;};
                if(count!=expected)throw error(n,"wrong argument count for hardware "+n.value);
                for(Ty t:args)checkKnown(t,Ty.INT,n);return result;
            }
            Ty ret=switch(n.value){
                case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;case "type"->Ty.STRING;case "size","read"->Ty.INT;case "write"->Ty.VOID;
                default->throw error(n,"unknown memory region method "+n.value);
            };
            boolean ok=switch(n.value){case "read"->count==1||count==2;case "write"->count==2||count==3;default->count==0;};
            if(!ok)throw error(n,"wrong argument count for memory region "+n.value);
            for(Ty t:args)checkKnown(t,Ty.INT,n);return ret;
        }
        Ty capMethod(Node n,Ty recv){
            int count=n.children.size()-1;
            if(Set.of("destroy","exists","type").contains(n.value)){
                Ty result=capMethodType(n,recv,List.of());if(count!=0)throw error(n,"lifecycle method takes no arguments");
                switch(n.value){case "destroy"->{if(recv==Ty.MEMORY)st(31,0,0);else call("device_destroy");}case "exists"->{ld(0,0,0);zeroCmp(0);cset(0,NE);}case "type"->stringLiteral(recv.label,n);}return result;
            }
            alive(0);push(0);List<Ty> args=new ArrayList<>();
            for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            Ty result=capMethodType(n,recv,args);for(int i=count;i>=0;i--)pop(i);
            if(recv!=Ty.MEMORY){call(recv==Ty.REGISTER?"register_read":n.value.equals("read")?"uart_read":n.value.equals("receive")?"uart_receive":n.value.equals("readable")?"uart_readable":"uart_write");return result;}
            switch(n.value){
                case "size"->call("region_size");
                case "read"->{if(count==1)imm(2,3);call("region_read");}
                case "write"->{if(count==2){mov(3,2);imm(2,3);}call("region_write");}
            }return result;
        }
        Ty defaultFieldType(Node n){
            if(n.tag.equals("funcref"))return functionType(n.value,n);
            if(n.tag.equals("call")){String name=a.path(n.children.get(0));if(name.equals("Memory.allocate"))return Ty.MEMORY;if(name.equals("device.get")||name.equals("hardware.register")){capArity(n,name,n.children.size()-1);deviceId(n,name);return name.equals("device.get")?Ty.UART:Ty.REGISTER;}}
            if(n.tag.equals("new"))return namedClass(n).type;
            if(n.tag.equals("array")){Ty e=null;for(Node c:n.children)e=arrayElement(e,defaultFieldType(c),c);return arrayOf(e==null?Ty.INT:e,n);}
            if(n.tag.equals("map")){Ty v=null;for(Node pair:n.children){require(defaultFieldType(pair.children.get(0)),Ty.STRING,pair);v=arrayElement(v,defaultFieldType(pair.children.get(1)),pair);}return mapOf(v==null?Ty.INT:v,n);}
            Object v=a.evaluate(n);if(a.numeric(v))return Ty.INT;if(v instanceof Boolean)return Ty.BOOL;if(v instanceof String)return Ty.STRING;throw error(n,"unsupported field default");
        }
        Node syntheticSuper(Node at){
            Node self=new Node("name","this",at.at,List.of());
            return new Node("expression","",at.at,List.of(new Node("supercall","",at.at,List.of(self))));
        }
        int countTag(Node n,String tag){int count=n.tag.equals(tag)?1:0;for(Node c:n.children)count+=countTag(c,tag);return count;}
        Node constructorBody(Klass k,Node n){
            Node body=n.children.get(n.children.size()-1);int calls=countTag(body,"supercall");
            if(!n.value.equals("init")){if(calls!=0)throw error(n,"super constructor call only in init");return n;}
            if(k.base==null){if(calls!=0)throw error(n,"super constructor requires a base class");return n;}
            boolean first=!body.children.isEmpty()&&body.children.get(0).tag.equals("expression")&&body.children.get(0).children.get(0).tag.equals("supercall");
            if(calls>1||(calls==1&&!first))throw error(n,"super constructor call must be first and unique");
            if(first)return n;
            List<Node> contents=new ArrayList<>();contents.add(syntheticSuper(n));contents.addAll(body.children);
            List<Node> c=new ArrayList<>(n.children);c.set(c.size()-1,new Node("block","",body.at,contents));return new Node("func",n.value,n.at,c);
        }
        void registerMethod(Klass k,Node n,boolean pub,Set<String> own){
            n=constructorBody(k,n);
            if(k.base==null&&(countTag(n,"supermethod")>0||countTag(n,"supermember")>0))throw error(n,"super requires a derived class");
            if(Set.of("destroy","exists","type").contains(n.value))throw error(n,"reserved lifecycle method "+n.value);
            List<Node> ps=new ArrayList<>();ps.add(new Node("parameter","this",n.at,List.of()));ps.addAll(n.children.subList(0,n.children.size()-1));
            if(ps.size()>8)throw error(n,"method supports at most seven explicit arguments");
            Set<String> names=new HashSet<>();for(Node p:ps)if(!names.add(p.value))throw error(p,"duplicate method parameter");
            String local=n.value+"/"+(ps.size()-1),key=k.key+"#"+local;
            if(!own.add(local))throw error(n,"duplicate method "+local);
            Method inherited=k.methods.get(local);
            if(inherited!=null&&(!inherited.exported||!pub))throw error(n,"cannot override private method or reduce visibility: "+local);
            Function f=new Function(n,List.copyOf(ps),k,n.value.equals("init"));k.methods.put(local,new Method(n.value,key,f,pub));functions.put(key,f);
        }
        void layout(Klass k,Set<Klass> active,Set<Klass> done){
            if(done.contains(k))return;if(!active.add(k))throw error(k.node,"cyclic inheritance");
            if(k.base!=null){layout(k.base,active,done);k.fields.putAll(k.base.fields);for(var entry:k.base.methods.entrySet())if(!entry.getKey().startsWith("init/"))k.methods.put(entry.getKey(),entry.getValue());}
            Set<String> own=new HashSet<>();
            for(Node raw:k.node.children.get(k.node.children.size()-1).children){
                Node n=raw;boolean pub=true;if(n.tag.equals("visibility")){pub=n.value.equals("public");n=n.children.get(0);}
                if(n.tag.equals("assign")){
                    String name=n.children.get(0).value;Node initial=n.children.get(1);Ty t=defaultFieldType(initial);
                    if(k.fields.size()>=128)throw error(n,"class field budget exceeded");
                    Field f=new Field(name,foldField(initial),t,8*(k.fields.size()+2),pub,k);
                    if(k.fields.putIfAbsent(name,f)!=null)throw error(n,"duplicate field or inherited field shadowing "+name);
                }else if(n.tag.equals("func"))registerMethod(k,n,pub,own);
            }
            if(k.base!=null&&own.stream().noneMatch(x->x.startsWith("init/"))){
                Node n=new Node("func","init",k.node.at,List.of(new Node("block","",k.node.at,List.of())));registerMethod(k,n,true,own);
            }
            active.remove(k);done.add(k);
        }
        void registerClasses(Node program){
            for(Node n:program.children)if(n.tag.equals("class")){
                Klass k=new Klass(n,fresh("print_object"),classes.size()+1);if(classes.putIfAbsent(k.key,k)!=null)throw error(n,"duplicate class");
            }
            for(Klass k:classes.values())if(k.node.children.size()==2){k.base=classes.get(k.node.children.get(0).value);if(k.base==null)throw error(k.node,"unknown base class");}
            Set<Klass> done=new HashSet<>();for(Klass k:classes.values())layout(k,new HashSet<>(),done);
            done.clear();for(Klass k:classes.values())checkDefaultCycles(k,new HashSet<>(),done);
        }
        void defaultDependencies(Node n,Set<Klass> out){if(n.tag.equals("new"))out.add(namedClass(n));for(Node c:n.children)defaultDependencies(c,out);}
        void checkDefaultCycles(Klass k,Set<Klass> active,Set<Klass> done){
            if(done.contains(k))return;if(!active.add(k))throw error(k.node,"cyclic object field default initialization");
            Set<Klass> deps=new LinkedHashSet<>();for(Field f:k.fields.values())defaultDependencies(f.initial,deps);
            for(Klass d:deps)checkDefaultCycles(d,active,done);active.remove(k);done.add(k);
        }
        Node foldField(Node n){
            if(n.tag.equals("funcref"))return n;
            if(n.tag.equals("call")&&Set.of("Memory.allocate","device.get","hardware.register").contains(a.path(n.children.get(0)))){
                List<Node> children=new ArrayList<>();children.add(n.children.get(0));for(int i=1;i<n.children.size();i++)children.add(foldField(n.children.get(i)));return new Node("call","",n.at,children);
            }
            if(n.tag.equals("new"))return new Node("new",n.value,n.at,n.children.stream().map(this::foldField).toList());
            if(Set.of("array","map","entry").contains(n.tag))return new Node(n.tag,"",n.at,n.children.stream().map(this::foldField).toList());
            Object v=a.evaluate(n);return new Node(v instanceof String?"string":v instanceof Boolean?"boolean":"number",v.toString(),n.at,List.of());
        }
        // An array is a compiler-only reference to [length, i64 elements...].
        // Assigning a reference shares immutable contents; index mutation creates a fresh value.
        void stringLiteral(String str,Node n){
            int[] cps=str.codePoints().toArray();imm(0,cps.length);call("alloc_array");
            for(int i=0;i<cps.length;i++){
                int cp=cps[i];if(cp>=0xd800&&cp<=0xdfff)throw error(n,"invalid Unicode scalar");
                imm(1,cp);imm(2,i);imm(3,8);madd(2,2,3,0);st(1,2,8);
            }
        }
        void toStringValue(Ty t,Node n){
            if(t==Ty.STRING)return;
            if(t==Ty.INT){call("int_to_string");return;}
            if(t==Ty.BOOL){String no=fresh("strfalse"),done=fresh("strend");zeroCmp(0);bc(EQ,no);stringLiteral("true",n);branch(done);label(no);stringLiteral("false",n);label(done);return;}
            throw error(n,"string conversion requires integer, boolean or string");
        }
        Ty array(Node n){
            imm(0,n.children.size());call("alloc_array");push(0);Ty element=null;
            for(int i=0;i<n.children.size();i++){
                Node c=n.children.get(i);Ty t=expr(c);requireValue(t,c);element=arrayElement(element,t,c);
                ld(1,31,0);imm(2,i);imm(3,8);madd(1,2,3,1);st(0,1,8);
            }
            pop(0);return arrayOf(element==null?Ty.INT:element,n);
        }
        Ty mapLiteral(Node n){
            imm(0,0);call("alloc_array");Ty value=null;
            for(Node pair:n.children){
                push(0);require(expr(pair.children.get(0)),Ty.STRING,pair);push(0);
                Ty v=expr(pair.children.get(1));requireValue(v,pair);value=arrayElement(value,v,pair);
                mov(2,0);pop(1);pop(0);call("map_put");
            }
            return mapOf(value==null?Ty.INT:value,n);
        }
        Ty index(Node n){
            Ty base=expr(n.children.get(0));Ty element=indexType(base,n);push(0);
            require(expr(n.children.get(1)),base.mapValue==null?Ty.INT:Ty.STRING,n);if(base.mapValue==null)call("num_index");mov(1,0);pop(0);call(base.mapValue==null?"array_get":"map_get");if(base==Ty.STRING)call("string_from_cp");return element;
        }
        void indexAssign(Node n,Node l,Node r){
            List<Node> indices=new ArrayList<>();List<Ty> containers=new ArrayList<>();Node root=l;
            while(root.tag.equals("index")){indices.add(root.children.get(1));root=root.children.get(0);}
            Collections.reverse(indices);
            Ty initial;Field f=null;
            if(root.tag.equals("name"))initial=load(root.value,root);
            else if(root.tag.equals("member")||root.tag.equals("supermember")){
                Klass k=klass(expr(root.children.get(0)),root);f=field(fieldClass(root,k,currentClass),root.value,currentClass,root);alive(0);push(0);ld(0,0,f.offset);initial=f.type;
            }else throw error(l,"collection mutation requires a variable or object field");
            Ty leaf=initial;
            for(int j=0;j<indices.size();j++){
                Node i=indices.get(j);Ty container=leaf;containers.add(container);
                if(container.element==null&&container.mapValue==null)throw error(i,"collection mutation requires a mutable array or map value");
                boolean map=container.mapValue!=null;leaf=map?container.mapValue:container.element;push(0);
                require(expr(i),map?Ty.STRING:Ty.INT,i);if(!map)call("num_index");push(0);
                if(!map||j!=indices.size()-1||!n.value.equals("=")){mov(1,0);ld(0,31,16);call(map?"map_get":"array_get");}
            }
            Ty actual;
            if(n.value.equals("="))actual=expr(r);
            else{push(0);Ty rhs=expr(r);pop(1);actual=bop(n.value.substring(0,1),leaf,rhs,n);}
            require(actual,leaf,n);
            for(int i=indices.size()-1;i>=0;i--){mov(2,0);pop(1);pop(0);call(containers.get(i).mapValue==null?"array_set":"map_put");}
            if(f!=null){pop(1);alive(1);st(0,1,f.offset);}else bind(root.value,initial,root);
        }
        void foreach(Node n){
            if(consts.containsKey(n.value))throw error(n,"foreach binding collides with constant");
            String arr=fresh("$foreach_array"),i=fresh("$foreach_index"),start=fresh("foreach"),step=fresh("step"),exit=fresh("exit");
            Ty seq=expr(n.children.get(0));Ty element=elementType(seq,n);if(seq.mapValue!=null){imm(1,0);call("map_project");seq=arrayOf(Ty.STRING,n);}bind(arr,seq,n);
            imm(0,0);bind(i,Ty.INT,n);Set<String> before=new LinkedHashSet<>(assigned);
            label(start);load(arr,n);ld(2,0,0);load(i,n);cmp(0,2);bc(HS,exit);
            mov(1,0);load(arr,n);call("array_get");if(seq==Ty.STRING)call("string_from_cp");bind(n.value,element,n);
            loops.push(new Loop(exit,step));statement(n.children.get(1));loops.pop();
            label(step);assigned=new LinkedHashSet<>(before);load(i,n);addi(0,0,1);bind(i,Ty.INT,n);branch(start);
            label(exit);assigned=before;assigned.remove(arr);assigned.remove(i);
        }
        Ty unary(Node n){Node x=n.children.get(0);String op=n.value;
            if(op.equals("++")||op.equals("--")){
                if(x.tag.equals("member")||x.tag.equals("supermember"))return fieldIncrement(n,x);
                if(!x.tag.equals("name"))throw error(n,"increment needs a local variable");
                require(load(x.value,x),Ty.INT,x);if(n.tag.equals("postfix"))push(0);
                mov(1,0);numberLiteral(1);bop(op.equals("++")?"+":"-",Ty.INT,Ty.INT,n);bind(x.value,Ty.INT,x);if(n.tag.equals("postfix"))pop(0);return Ty.INT;
            }
            if(op.equals("-")&&x.tag.equals("number"))return value(a.negate(a.evaluate(x),n),n);
            Ty t=expr(x);if(op.equals("#")){if(t.element==null&&t.mapValue==null&&t!=Ty.STRING)throw error(n,"length requires collection or string");ld(0,0,0);if(t.mapValue!=null){imm(1,2);udiv(0,0,1);}call("num_encode");return Ty.INT;}switch(op){case "+"->require(t,Ty.INT,n);case "-"->{require(t,Ty.INT,n);imm(1,1);imm(2,1);call("num_addsub");}case "~"->{require(t,Ty.INT,n);call("num_bit_not");}case "!","not"->{require(t,Ty.BOOL,n);zeroCmp(0);cset(0,EQ);return Ty.BOOL;}default->throw error(n,"unsupported unary operation: "+op);}return Ty.INT;
        }
        Ty binary(Node n){String op=n.value;
            if(optLevel>=2){Fold f=fold(n,0);if(f!=null){foldHits++;numberLiteral(f.value);return Ty.INT;}}
            Ty l=expr(n.children.get(0));
            if(op.equals("and")||op.equals("or")){require(l,Ty.BOOL,n);String done=fresh("short");zeroCmp(0);bc(op.equals("and")?EQ:NE,done);require(expr(n.children.get(1)),Ty.BOOL,n);label(done);return Ty.BOOL;}
            if(optLevel>=1&&l==Ty.INT&&optStep()){
                Long v=compactLiteral(n.children.get(1));Rewrite rewrite=v==null?null:RULES.get(new RuleKey(op,v));
                if(rewrite!=null){ruleHits++;if(rewrite==Rewrite.SQUARE){mov(1,0);call("num_mul");}return Ty.INT;}
            }
            push(0);Ty r=expr(n.children.get(1));pop(1);return bop(op,l,r,n);
        }
        Ty bop(String op,Ty l,Ty r,Node n){
            if(op.equals("==")||op.equals("!=")){requireValue(l,n);requireValue(r,n);if((l.functionKey==null||r.functionKey==null)&&(l.klass==null||r.klass==null||!assignable(l,r)))require(r,l,n);if(l==Ty.INT){call("num_equal");if(op.equals("!=")){zeroCmp(0);cset(0,EQ);}return Ty.BOOL;}if(l.element!=null||l.mapValue!=null||l==Ty.STRING){call(equalLabel(l));if(op.equals("!=")){zeroCmp(0);cset(0,EQ);}return Ty.BOOL;}cmp(1,0);cset(0,op.equals("==")?EQ:NE);return Ty.BOOL;}
            if(op.equals("+")&&(l==Ty.STRING||r==Ty.STRING)){
                if(r!=Ty.STRING){push(1);toStringValue(r,n);pop(1);}
                if(l!=Ty.STRING){push(0);mov(0,1);toStringValue(l,n);mov(1,0);pop(0);}
                call("string_concat");return Ty.STRING;
            }
            require(l,Ty.INT,n);require(r,Ty.INT,n);
            switch(op){
                case "+","-"->{imm(2,op.equals("+")?0:1);call("num_addsub");return Ty.INT;}
                case "*"->{call("num_mul");return Ty.INT;}
                case "/","%"->{imm(2,op.equals("/")?0:1);call("num_divrem");return Ty.INT;}
                case "**"->{call("num_pow");return Ty.INT;}
                case "&","|","^"->{imm(2,op.equals("&")?0:op.equals("|")?1:2);call("num_bitwise");return Ty.INT;}
                case "<<",">>"->{imm(2,op.equals("<<")?0:1);call("num_shift");return Ty.INT;}
                case "<",">","<=",">="->{call("num_compare");zeroCmp(0);cset(0,switch(op){case "<"->LT;case ">"->GT;case "<="->LE;default->GE;});return Ty.BOOL;}
                default->throw error(n,"unsupported runtime operator: "+op);
            }
        }
        Ty ioCallType(String name,List<Ty> args,Node n){
            if(args.size()!=IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            if(name.equals("io.read")){checkKnown(args.get(0),Ty.INT,n);return Ty.ARRAY;}
            if(name.equals("io.write")){Ty t=args.get(0);if(t!=Ty.UNKNOWN&&t!=Ty.STRING&&t!=Ty.ARRAY)throw error(n,"io.write requires string or numeric byte array");return Ty.VOID;}
            return Ty.STRING;
        }
        Ty ioCall(Node n,String name){
            int count=n.children.size()-1;if(count!=IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            List<Ty> args=new ArrayList<>();if(count==1){Ty t=expr(n.children.get(1));requireValue(t,n);args.add(t);}
            Ty ret=ioCallType(name,args,n);
            switch(name){
                case "io.read"->{call("num_index");call("io_read");}
                case "io.readKey"->call("io_read_key");
                case "io.readLine"->call("io_read_line");
                case "io.write"->call(args.get(0)==Ty.STRING?"printstring":"io_write_bytes");
            }return ret;
        }
        Ty textCallType(String name,List<Ty> args,Node n){
            if(args.size()!=TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            switch(name){
                case "string.decode"->checkKnown(args.get(0),Ty.ARRAY,n);
                case "string.join"->{checkKnown(args.get(0),arrayOf(Ty.STRING,n),n);checkKnown(args.get(1),Ty.STRING,n);}
                default->{for(Ty t:args)checkKnown(t,Ty.STRING,n);}
            }
            return name.equals("string.split")?arrayOf(Ty.STRING,n):name.equals("string.encode")?Ty.ARRAY:Ty.STRING;
        }
        Ty textCall(Node n,String name){
            int count=n.children.size()-1;if(count!=TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            List<Ty> args=new ArrayList<>();for(int i=1;i<=count;i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            Ty result=textCallType(name,args,n);for(int i=count-1;i>=0;i--)pop(i);
            if(name.equals("string.upper")||name.equals("string.lower")){needsCaseTables=true;imm(1,name.equals("string.upper")?0:1);call("string_case");}
            else call(name.replace('.','_'));
            return result;
        }
        Ty arrayCallType(String name,List<Ty> args,Node n){
            if(args.size()!=ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            Ty t=args.get(0);
            if(t==Ty.UNKNOWN)return Ty.UNKNOWN;
            if(t.element==null)throw error(n,"expected ARRAY, found "+t);
            Ty e=t.element;
            switch(name){
                case "array.append","array.contains","array.indexOf"->checkKnown(args.get(1),e,n);
                case "array.insert"->{checkKnown(args.get(1),Ty.INT,n);checkKnown(args.get(2),e,n);}
                case "array.remove"->checkKnown(args.get(1),Ty.INT,n);
                case "array.slice"->{checkKnown(args.get(1),Ty.INT,n);checkKnown(args.get(2),Ty.INT,n);}
                case "array.concat"->checkKnown(args.get(1),t,n);
                case "array.sort"->require(t,Ty.ARRAY,n);
            }
            return name.equals("array.contains")?Ty.BOOL:name.equals("array.indexOf")?Ty.INT:t;
        }
        Ty arrayCall(Node n,String name){
            int count=n.children.size()-1;if(count!=ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            List<Ty> args=new ArrayList<>();for(int i=1;i<=count;i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);if((name.equals("array.slice")&&i>=2)||(i==2&&Set.of("array.remove","array.insert").contains(name))){require(t,Ty.INT,n);call("num_index");}push(0);}
            Ty ret;
            if(callbackBuiltin(name)){Ty source=args.get(0);if(source.element==null)throw error(n,"expected ARRAY for "+name);String key=functionTarget(args.get(1),1,n);Unit u=units.get(new Signature(key,List.of(source.element)));if(u==null)throw error(n,"unresolved callback specialization");ret=callbackResult(name,source,u.result,n);for(int i=count-1;i>=0;i--)pop(i);String label=callbackLabels.computeIfAbsent(new CallbackKey(u,name.equals("array.filter")),k->fresh("array_callback"));call(label);return ret;}
            ret=arrayCallType(name,args,n);for(int i=count-1;i>=0;i--)pop(i);
            switch(name){
                case "array.append"->{mov(2,1);ld(1,0,0);imm(3,0);call("array_edit");}
                case "array.insert"->{imm(3,0);call("array_edit");}
                case "array.remove"->{imm(2,0);imm(3,1);call("array_edit");}
                case "array.slice"->call("string_slice");
                case "array.concat"->{mov(2,0);mov(0,1);mov(1,2);call("string_concat");}
                case "array.reverse"->call("array_reverse");
                case "array.sort"->call("array_sort");
                case "array.contains","array.indexOf"->{Ty e=args.get(0).element;String label=arrayFindLabels.computeIfAbsent(e,k->fresh("array_find"));if(e==Ty.STRING||childType(e)!=null)equalLabel(e);call(label);if(name.equals("array.contains")){imm(1,-1);cmp(0,1);cset(0,NE);}}
            }return ret;
        }
        Ty coreType(String name,List<Ty> args,Node n){
            if(args.size()!=CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            for(Ty t:args)if(t==Ty.VOID)throw error(n,"void argument to "+name);
            Ty t=args.get(0);
            switch(name){
                case "type":return Ty.STRING;
                case "is":checkKnown(args.get(1),Ty.STRING,n);return Ty.BOOL;
                case "assert":checkKnown(t,Ty.BOOL,n);return Ty.VOID;
                case "boolean":if(t!=Ty.UNKNOWN&&t!=Ty.INT&&t!=Ty.BOOL&&t!=Ty.STRING)throw error(n,"boolean requires number, boolean or string");return Ty.BOOL;
                case "number":if(t!=Ty.UNKNOWN&&t!=Ty.INT&&t!=Ty.BOOL&&t!=Ty.STRING)throw error(n,"number requires number, boolean or string");return Ty.INT;
                case "math.sum":checkKnown(t,Ty.ARRAY,n);return Ty.INT;
                default:for(Ty x:args)checkKnown(x,Ty.INT,n);return Ty.INT;
            }
        }
        void coreTypeName(Ty t,Node n){
            if(t.klass!=null){dispatchType(t.klass,n);return;}
            String name=t==Ty.INT?"number":t==Ty.BOOL?"boolean":t==Ty.STRING?"string":t.element!=null?"array":t.mapValue!=null?"map":t.functionKey!=null?"function":t.label;
            stringLiteral(name,n);
        }
        Ty coreCall(Node n,String name){
            if(n.children.size()-1!=CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            List<Ty> args=new ArrayList<>();
            for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            Ty result=coreType(name,args,n);for(int i=args.size()-1;i>=0;i--)pop(i);
            Ty t=args.get(0);
            switch(name){
                case "type"->coreTypeName(t,n);
                case "is"->{push(1);coreTypeName(t,n);pop(1);call("array_equal");}
                case "assert"->{zeroCmp(0);bc(EQ,"assert_trap");}
                case "boolean"->{if(t==Ty.INT){mov(1,0);imm(0,1);call("num_compare");zeroCmp(0);cset(0,NE);}else if(t==Ty.STRING){ld(0,0,0);zeroCmp(0);cset(0,NE);}}
                case "number"->{if(t==Ty.BOOL)call("num_encode");else if(t==Ty.STRING)call("number_parse");}
                case "math.abs"->call("math_abs");
                case "math.min","math.max"->{imm(2,name.equals("math.max")?1:0);call("math_minmax");}
                case "math.floor","math.ceil","math.round"->{imm(1,name.equals("math.floor")?0:name.equals("math.ceil")?1:2);call("math_round");}
                case "math.pow"->{mov(2,0);mov(0,1);mov(1,2);call("num_pow");}
                case "math.gcd","math.lcm"->{imm(2,name.equals("math.lcm")?1:0);call("math_gcd");}
                case "math.sum"->call("math_sum");
                case "math.sqrt"->call("math_sqrt");
            }return result;
        }
        String functionTarget(Ty fn,int count,Node n){
            if(fn.functionKey==null)throw error(n,"expected function value, found "+fn);
            if(functions.get(fn.functionKey).params.size()!=count)throw error(n,"wrong argument count for function value "+functionName(fn.functionKey));
            return fn.functionKey;
        }
        Ty invokeValue(Node n){
            Ty fn=expr(n.children.get(0));int count=n.children.size()-1;String key=functionTarget(fn,count,n);
            List<Ty> args=new ArrayList<>();for(int i=1;i<=count;i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
            Unit u=units.get(new Signature(key,args));if(u==null||u.result==Ty.UNKNOWN)throw error(n,"unresolved function value specialization");
            for(int i=count-1;i>=0;i--)pop(i);call(u.label);return u.result;
        }
        Ty invoke(Node n){
            String name=a.path(n.children.get(0));int count=n.children.size()-1;
            if(IO_BUILTINS.containsKey(name))return ioCall(n,name);
            if(TEXT_BUILTINS.containsKey(name))return textCall(n,name);
            if(ARRAY_BUILTINS.containsKey(name))return arrayCall(n,name);
            if(CORE_BUILTINS.containsKey(name))return coreCall(n,name);
            if(CAP_BUILTINS.contains(name))return capCall(n,name);
            if(STRING_BUILTINS.containsKey(name)){
                if(count!=STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
                if(name.equals("string")){Ty t=expr(n.children.get(1));toStringValue(t,n);return Ty.STRING;}
                if(name.equals("string.fromCodePoint")){require(expr(n.children.get(1)),Ty.INT,n);call("num_cp");call("string_from_cp");return Ty.STRING;}
                require(expr(n.children.get(1)),Ty.STRING,n);
                if(name.equals("string.length")){ld(0,0,0);call("num_encode");return Ty.INT;}
                push(0);
                if(name.equals("string.indexOf")||name.equals("string.contains")){
                    require(expr(n.children.get(2)),Ty.STRING,n);mov(1,0);pop(0);call("string_index_of");
                    if(name.equals("string.contains")){zeroCmp(0);cset(0,GE);return Ty.BOOL;}call("num_encode");return Ty.INT;
                }
                require(expr(n.children.get(2)),Ty.INT,n);call("num_index");
                if(name.equals("string.codePointAt")){mov(1,0);pop(0);call("array_get");call("num_encode");return Ty.INT;}
                push(0);require(expr(n.children.get(3)),Ty.INT,n);call("num_index");mov(2,0);pop(1);pop(0);call("string_slice");return Ty.STRING;
            }
            if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and value");require(expr(n.children.get(1)),Ty.INT,n);call("num_index");push(0);Ty t=expr(n.children.get(2));requireValue(t,n);mov(1,0);pop(0);call("array_fill");return arrayOf(t,n);}
            if(MAP_BUILTINS.containsKey(name)){
                if(count!=MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
                List<Ty> args=new ArrayList<>();for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n);args.add(t);push(0);}
                Ty result=mapCallType(name,args,n);for(int i=count-1;i>=0;i--)pop(i);
                switch(name){
                    case "map.empty"->{imm(0,0);call("alloc_array");}
                    case "map.keys","map.values"->{imm(1,name.equals("map.keys")?0:1);call("map_project");}
                    default->call(name.replace('.','_'));
                }return result;
            }
            if(!functions.containsKey(name+"/"+count))throw error(n,"unresolved runtime function: "+name+"/"+count);
            List<Ty> args=new ArrayList<>();
            for(int i=1;i<n.children.size();i++){Ty t=expr(n.children.get(i));requireValue(t,n.children.get(i));args.add(t);push(0);}
            Unit u=units.get(new Signature(name+"/"+count,args));
            if(u==null||u.result==Ty.UNKNOWN)throw error(n,"unresolved specialization: "+name+args);
            for(int i=count-1;i>=0;i--)pop(i);call(u.label);return u.result;
        }
        void schedule(Unit u){if(queued.add(u))pending.addLast(u);}
        Unit specialize(String key,List<Ty> args,Node site){
            Signature sig=new Signature(key,args);Unit old=units.get(sig);if(old!=null)return old;
            if(units.size()>=512)throw error(site,"specialization budget exceeded (512 concrete signatures)");
            Function f=functions.get(key);if(f==null)throw error(site,"unresolved runtime function: "+key);
            Unit u=new Unit(f,args,fresh("fn"),f.node.children.get(f.node.children.size()-1));
            units.put(sig,u);schedule(u);return u;
        }
        Ty merge(Ty l,Ty r,Node n,String what){
            if(l==null||l==Ty.UNKNOWN)return r;if(r==null||r==Ty.UNKNOWN)return l;
            if(l!=r)throw error(n,"inconsistent "+what+": "+l+" vs "+r);return l;
        }
        Ty mapCallType(String name,List<Ty> args,Node n){
            if(args.contains(Ty.UNKNOWN))return Ty.UNKNOWN;
            if(name.equals("map.empty"))return mapOf(args.get(0),n);
            Ty t=args.get(0),v=mapValue(t,n);
            switch(name){
                case "map.get","map.contains","map.remove","map.put"->{require(args.get(1),Ty.STRING,n);if(name.equals("map.put"))require(args.get(2),v,n);}
                case "map.merge"->require(args.get(1),t,n);
            }
            return switch(name){case "map.get"->v;case "map.contains"->Ty.BOOL;case "map.keys"->arrayOf(Ty.STRING,n);case "map.values"->arrayOf(v,n);default->t;};
        }
        Ty plusType(Ty l,Ty r){if(l==Ty.STRING||r==Ty.STRING)return Ty.STRING;if(l==Ty.UNKNOWN||r==Ty.UNKNOWN)return Ty.UNKNOWN;return Ty.INT;}
        final class Infer {
            final Unit owner;final Map<String,Ty> vars=new LinkedHashMap<>();Ty result;Klass defaultOwner;
            Infer(Unit u){owner=u;if(u.function!=null)for(int i=0;i<u.args.size();i++)vars.put(u.function.params.get(i).value,u.args.get(i));}
            void tick(Node n){if(--inferenceBudget<0)throw error(n,"type inference budget exceeded");}
            Ty constant(Object v,Node n){if(a.numeric(v))return Ty.INT;if(v instanceof Boolean)return Ty.BOOL;if(v instanceof String)return Ty.STRING;throw error(n,"runtime object not implemented");}
            void put(String k,Ty t,Node n){if(t==Ty.VOID)throw error(n,"cannot bind a void result");Ty old=vars.get(k);vars.put(k,old!=null&&assignable(t,old)?old:merge(old,t,n,"type for "+k));}
            Ty expression(Node n){
                tick(n);return switch(n.tag){
                    case "number"->Ty.INT;
                    case "boolean"->Ty.BOOL;
                    case "string"->Ty.STRING;
                    case "name"->consts.containsKey(n.value)?constant(consts.get(n.value),n):vars.getOrDefault(n.value,Ty.UNKNOWN);
                    case "funcref"->functionType(n.value,n);
                    case "valuecall"->{Ty fn=expression(n.children.get(0));List<Ty> args=new ArrayList<>();for(int i=1;i<n.children.size();i++)args.add(expression(n.children.get(i)));if(fn==Ty.UNKNOWN||args.contains(Ty.UNKNOWN))yield Ty.UNKNOWN;String key=functionTarget(fn,args.size(),n);if(args.contains(Ty.VOID))throw error(n,"void argument to function value");Unit u=specialize(key,args,n);u.users.add(owner);yield u.result;}
                    case "array"->{Ty e=null;for(Node c:n.children)e=arrayElement(e,expression(c),c);yield arrayOf(e==null?Ty.INT:e,n);}
                    case "map"->{Ty v=null;for(Node pair:n.children){Ty key=expression(pair.children.get(0));if(key!=Ty.UNKNOWN)require(key,Ty.STRING,pair);v=arrayElement(v,expression(pair.children.get(1)),pair);}yield mapOf(v==null?Ty.INT:v,n);}
                    case "index"->{Ty b=expression(n.children.get(0));expression(n.children.get(1));yield indexType(b,n);}
                    case "unary","postfix"->{expression(n.children.get(0));yield Set.of("!","not").contains(n.value)?Ty.BOOL:Ty.INT;}
                    case "binary"->{Ty l=expression(n.children.get(0)),r=expression(n.children.get(1));yield Set.of("==","!=","<",">","<=",">=","and","or").contains(n.value)?Ty.BOOL:n.value.equals("+")?plusType(l,r):Ty.INT;}
                    case "call"->callType(n);
                    case "methodcall"->methodType(n);
                    case "supercall","supermethod"->superType(n);
                    case "new"->newType(n);
                    case "member","supermember"->{Ty t=expression(n.children.get(0));yield t==Ty.UNKNOWN?Ty.UNKNOWN:field(fieldClass(n,klass(t,n),caller()),n.value,caller(),n).type;}
                    default->throw error(n,"runtime expression not implemented: "+n.tag);
                };
            }
            Klass caller(){return defaultOwner!=null?defaultOwner:owner.function==null?null:owner.function.owner;}
            Ty useMethod(Method m,List<Ty> args,Node n){
                if(args.contains(Ty.VOID))throw error(n,"void result cannot be a method argument");
                if(args.contains(Ty.UNKNOWN))return Ty.UNKNOWN;
                Unit callee=specialize(m.key,receiverArgs(m,args),n);callee.users.add(owner);return callee.result;
            }
            Ty newType(Node n){
                Klass k=namedClass(n);List<Ty> args=new ArrayList<>();args.add(k.type);for(Node a:n.children)args.add(expression(a));
                Klass saved=defaultOwner;for(Field f:k.fields.values()){defaultOwner=f.owner;expression(f.initial);}defaultOwner=saved;
                Method init=k.methods.get("init/"+n.children.size());
                if(init==null){if(!n.children.isEmpty()||k.methods.keySet().stream().anyMatch(x->x.startsWith("init/")))throw error(n,"no matching constructor for "+k.name);}
                else{if(!init.exported&&caller()!=k)throw error(n,"private constructor "+k.name);Ty t=useMethod(init,args,n);if(t!=Ty.VOID&&t!=Ty.UNKNOWN)throw error(n,"constructor must not return a value");}
                return k.type;
            }
            Ty methodType(Node n){
                Ty recv=expression(n.children.get(0));List<Ty> args=new ArrayList<>();args.add(recv);
                for(int i=1;i<n.children.size();i++)args.add(expression(n.children.get(i)));
                if(recv==Ty.UNKNOWN)return Ty.UNKNOWN;if(capability(recv))return capMethodType(n,recv,args.subList(1,args.size()));Klass k=klass(recv,n);int count=args.size()-1;
                if(Set.of("destroy","exists","type").contains(n.value)){
                    if(count!=0)throw error(n,"object lifecycle method takes no arguments");
                    return switch(n.value){case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;default->Ty.STRING;};
                }
                if(n.value.equals("init"))throw error(n,"constructor can only be invoked by new");
                Method m=method(k,n.value,count,caller(),n);Ty result=useMethod(m,args,n);
                if(m.exported)for(Klass c:descendants(k)){
                    Ty r=useMethod(method(c,n.value,count,caller(),n),args,n);
                    if(r!=Ty.UNKNOWN&&result!=Ty.UNKNOWN&&!assignable(r,result))throw error(n,"incompatible override return type");
                }
                return result;
            }
            Ty superType(Node n){
                List<Ty> args=new ArrayList<>();for(Node c:n.children)args.add(expression(c));
                Method m=superTarget(caller(),n,args.size()-1);return m==null?Ty.VOID:useMethod(m,args,n);
            }
            Ty callType(Node n){
                String name=a.path(n.children.get(0));int count=n.children.size()-1;
                List<Ty> args=new ArrayList<>();
                for(int i=1;i<n.children.size();i++)args.add(expression(n.children.get(i)));
                if(STRING_BUILTINS.containsKey(name)){if(count!=STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);return name.equals("string.contains")?Ty.BOOL:Set.of("string.length","string.codePointAt","string.indexOf").contains(name)?Ty.INT:Ty.STRING;}
                if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and value");return arrayOf(args.get(1),n);}
                if(MAP_BUILTINS.containsKey(name)){if(count!=MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);return mapCallType(name,args,n);}
                if(IO_BUILTINS.containsKey(name))return ioCallType(name,args,n);
                if(TEXT_BUILTINS.containsKey(name))return textCallType(name,args,n);
                if(ARRAY_BUILTINS.containsKey(name)){
                    if(callbackBuiltin(name)){if(count!=2)throw error(n,"wrong argument count for "+name);Ty source=args.get(0),fn=args.get(1);if(source==Ty.UNKNOWN||fn==Ty.UNKNOWN)return Ty.UNKNOWN;if(source.element==null)throw error(n,"expected ARRAY for "+name);String key=functionTarget(fn,1,n);Unit u=specialize(key,List.of(source.element),n);u.users.add(owner);return callbackResult(name,source,u.result,n);}
                    return arrayCallType(name,args,n);
                }
                if(CORE_BUILTINS.containsKey(name))return coreType(name,args,n);
                if(CAP_BUILTINS.contains(name))return capCallType(n,name,args);
                String key=name+"/"+count;
                if(!functions.containsKey(key))throw error(n,"unresolved runtime function: "+key);
                if(args.contains(Ty.VOID))throw error(n,"void result cannot be a function argument");
                if(args.contains(Ty.UNKNOWN))return Ty.UNKNOWN;
                Unit callee=specialize(key,args,n);callee.users.add(owner);return callee.result;
            }
            void stmt(Node n){
                tick(n);
                switch(n.tag){
                    case "program","block"->{for(Node c:n.children)stmt(c);}
                    case "assign"->{Node l=n.children.get(0);Ty t=expression(n.children.get(1));if(l.tag.equals("name"))put(l.value,n.value.equals("=")?t:n.value.equals("+=")?plusType(vars.getOrDefault(l.value,Ty.UNKNOWN),t):Ty.INT,n);else if(l.tag.equals("index")||l.tag.equals("member")||l.tag.equals("supermember"))expression(l);else throw error(n,"assignment requires a local variable or array element");}
                    case "expression"->{Node x=n.children.get(0);if(x.tag.equals("call")){
                        String name=a.path(x.children.get(0));
                        if(Set.of("io.print","io.println").contains(name)){if(x.children.size()!=2)throw error(x,"expected one argument");Node v=x.children.get(1);if(staticValue(v).isEmpty())expression(v);break;}
                        if(name.equals("hardware.halt")){if(x.children.size()!=1)throw error(x,"halt takes no arguments");break;}
                    }expression(x);}
                    case "if"->{expression(n.children.get(0));stmt(n.children.get(1));if(n.children.size()>2)stmt(n.children.get(2));}
                    case "while"->{expression(n.children.get(0));stmt(n.children.get(1));}
                    case "for"->{stmt(n.children.get(0));expression(n.children.get(1));stmt(n.children.get(3));stmt(n.children.get(2));}
                    case "foreach"->{Ty seq=expression(n.children.get(0));put(n.value,elementType(seq,n),n);stmt(n.children.get(1));}
                    case "return"->{if(owner.function==null)throw error(n,"return outside function");Ty t=n.children.isEmpty()?Ty.VOID:expression(n.children.get(0));if(!n.children.isEmpty()&&t==Ty.VOID)throw error(n,"cannot return a void expression");result=merge(result,t,n,"return types");}
                    case "break","continue","empty"->{}
                    default->throw error(n,"native statement not implemented: "+n.tag);
                }
            }
            Ty run(){stmt(owner.body);return result==null?Ty.VOID:result;}
        }
        void shapeCheck(Node n){
            if(n.tag.equals("call")){
                String name=a.path(n.children.get(0));int count=n.children.size()-1;
                if(Set.of("io.print","io.println").contains(name)){if(count!=1)throw error(n,"expected one argument");}
                else if(name.equals("hardware.halt")){if(count!=0)throw error(n,"halt takes no arguments");}
                else if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and integer value");}
                else if(STRING_BUILTINS.containsKey(name)){if(count!=STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
                else if(MAP_BUILTINS.containsKey(name)){if(count!=MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
                else if(IO_BUILTINS.containsKey(name)){if(count!=IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
                else if(TEXT_BUILTINS.containsKey(name)){if(count!=TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
                else if(ARRAY_BUILTINS.containsKey(name)){if(count!=ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
                else if(CORE_BUILTINS.containsKey(name)){if(count!=CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
                else if(CAP_BUILTINS.contains(name)){capArity(n,name,count);if(name.equals("device.get")||name.equals("hardware.register"))deviceId(n,name);}
                else if(!functions.containsKey(name+"/"+count))throw error(n,"unresolved runtime function: "+name+"/"+count);
                for(int i=1;i<n.children.size();i++)shapeCheck(n.children.get(i));return;
            }
            if(!Set.of("block","assign","expression","if","while","for","foreach","return","break","continue","empty","number","boolean","string","name","array","map","entry","index","unary","postfix","binary","member","methodcall","new","supermember","supermethod","supercall","funcref","valuecall").contains(n.tag))
                throw error(n,"native node not implemented: "+n.tag);
            for(Node c:n.children)shapeCheck(c);
        }
        void infer(Node program){
            List<Node> init=program.children.stream().filter(n->!Set.of("func","const","class").contains(n.tag)).toList();
            Unit root=new Unit(null,List.of(),"entry",new Node("program","",program.at,init));schedule(root);
            while(!pending.isEmpty()){
                Unit u=pending.removeFirst();queued.remove(u);Ty actual=new Infer(u).run();
                Ty merged=merge(u.result,actual,u.body,"return types");
                if(merged!=u.result){u.result=merged;for(Unit user:u.users)schedule(user);}
            }
            for(Unit u:units.values()){if(u.result==Ty.UNKNOWN)throw error(u.function.node,"cannot infer return type for specialization "+u.args+"; provide a concrete return path");if(u.function.constructor&&u.result!=Ty.VOID)throw error(u.function.node,"constructor must not return a value");}
        }
        Optional<Object> staticValue(Node n){try{return Optional.of(a.evaluate(n));}catch(Diagnostic ignored){return Optional.empty();}}
        void text(String s){for(byte b:s.getBytes(StandardCharsets.UTF_8)){imm(0,b&255);call("putc");}}
        void printValue(Ty t,Node n){
            requireValue(t,n);
            if(t==Ty.INT)call("printnum");else if(t==Ty.ARRAY)call("printarray");else if(t.element!=null||t.mapValue!=null){imm(1,8);imm(2,0);call(arrayPrintLabel(t));}else if(t==Ty.STRING)call("printstring");
            else if(t==Ty.MEMORY)call("print_region");
            else if(t==Ty.UART||t==Ty.REGISTER)call("print_device");
            else if(t.functionKey!=null)text("func "+functionName(t.functionKey));
            else if(t.klass!=null){imm(1,8);imm(2,0);call(t.klass.printLabel);}
            else{String no=fresh("false"),done=fresh("boolend");zeroCmp(0);bc(EQ,no);text("true");branch(done);label(no);text("false");label(done);}
        }
        void print(Node n){Optional<Object> v=staticValue(n);if(v.isPresent()){text(v.get().toString());return;}printValue(expr(n),n);}
        void objectRuntime(){
            // Bounded, side-effect-free representation. Method bodies are never invoked.
            for(Klass k:classes.values()){
                label(k.printLabel);ld(16,0,8);
                for(Klass c:descendants(k)){imm(17,c.id);cmp(16,17);bc(EQ,c.printBody);}
                branch("object_trap");
            }
            for(Klass k:classes.values()){
                String depth=fresh("object_depth"),done=fresh("object_print_done"),scan=fresh("object_scan"),cycle=fresh("object_cycle"),body=fresh("object_body");
                label(k.printBody);alive(0);push(30);push(19);push(20);push(21);mov(19,0);mov(20,1);mov(21,2);mov(3,21);
                label(scan);zeroCmp(3);bc(EQ,body);ld(4,3,8);cmp(4,19);bc(EQ,cycle);ld(3,3,0);branch(scan);
                label(body);zeroCmp(20);bc(EQ,depth);subi(31,31,16);checkStack();st(21,31,0);st(19,31,8);mov(21,31);text(k.name+" {");
                boolean first=true;for(Field f:k.fields.values())if(f.exported){
                    if(!first)text(",");text(" "+f.name+": ");ld(0,19,f.offset);
                    if(f.type==Ty.STRING)call("print_quoted");
                    else if(f.type.element!=null||f.type.mapValue!=null){subi(1,20,1);mov(2,21);call(arrayPrintLabel(f.type));}
                    else if(f.type.klass!=null){subi(1,20,1);mov(2,21);call(f.type.klass.printLabel);}
                    else printValue(f.type,k.node);
                    first=false;
                }
                Set<String> names=new LinkedHashSet<>();for(Method m:k.methods.values())if(m.exported&&!m.name.equals("init"))names.add(m.name);
                for(String name:names){if(!first)text(",");text(" func "+name);first=false;}
                text(" }");addi(31,31,16);branch(done);label(depth);text("<max depth>");branch(done);label(cycle);text("<cycle>");label(done);pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
            }
            label("print_object_array");push(30);push(0);push(19);push(20);push(21);mov(19,0);ld(20,19,0);addi(19,19,8);imm(21,256);text("[");
            label("object_array_loop");zeroCmp(20);bc(EQ,"object_array_done");zeroCmp(21);bc(EQ,"object_array_limit");ld(0,19,0);call("printnum");addi(19,19,8);subi(20,20,1);subi(21,21,1);zeroCmp(20);bc(EQ,"object_array_done");text(", ");branch("object_array_loop");
            label("object_array_limit");text("...");label("object_array_done");text("]");pop(21);pop(20);pop(19);pop(0);pop(30);emit(0xd65f03c0);
            label("print_quoted");push(30);push(19);push(20);push(21);push(22);mov(19,0);ld(20,19,0);addi(19,19,8);imm(22,256);text("\"");
            label("quoted_loop");zeroCmp(20);bc(EQ,"quoted_done");zeroCmp(22);bc(EQ,"quoted_limit");ld(21,19,0);addi(19,19,8);subi(20,20,1);subi(22,22,1);
            imm(0,'\"');cmp(21,0);bc(EQ,"quoted_escape");imm(0,'\\');cmp(21,0);bc(EQ,"quoted_escape");
            imm(0,32);cmp(21,0);bc(LO,"quoted_control");mov(0,21);call("putcp");branch("quoted_loop");
            label("quoted_escape");text("\\");mov(0,21);call("putcp");branch("quoted_loop");
            label("quoted_control");text("\\u00");imm(1,16);udiv(2,21,1);addi(0,2,'0');call("putc");imm(1,16);udiv(2,21,1);msub(0,2,1,21);imm(1,10);cmp(0,1);bc(LO,"quoted_hex_digit");addi(0,0,'a'-10);branch("quoted_hex_out");label("quoted_hex_digit");addi(0,0,'0');label("quoted_hex_out");call("putc");branch("quoted_loop");
            label("quoted_limit");text("...");label("quoted_done");text("\"");pop(22);pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("object_trap");text("Virel trap: destroyed object reference\r\n");branch("halt");
        }
        void callStatement(Node n){String name=a.path(n.children.get(0));if(name.equals("io.print")||name.equals("io.println")){if(n.children.size()!=2)throw error(n,"expected one argument");print(n.children.get(1));if(name.equals("io.println"))text("\r\n");return;}if(name.equals("hardware.halt")){if(n.children.size()!=1)throw error(n,"halt takes no arguments");branch("halt");return;}expr(n);}
        void statement(Node n){switch(n.tag){
            case "program","block"->{for(Node x:n.children)statement(x);}
            case "assign"->{Node l=n.children.get(0),r=n.children.get(1);if(l.tag.equals("index")){indexAssign(n,l,r);break;}if(l.tag.equals("member")||l.tag.equals("supermember")){fieldAssign(n,l,r);break;}if(!l.tag.equals("name"))throw error(l,"assignment requires a local variable or array element");Ty t;if(n.value.equals("="))t=expr(r);else{Ty old=load(l.value,l);push(0);Ty next=expr(r);pop(1);t=bop(n.value.substring(0,1),old,next,n);}bind(l.value,t,l);}
            case "expression"->{Node x=n.children.get(0);if(x.tag.equals("call"))callStatement(x);else expr(x);}
            case "if"->{require(expr(n.children.get(0)),Ty.BOOL,n);String no=fresh("else"),end=fresh("ifend");zeroCmp(0);bc(EQ,no);Set<String> before=new LinkedHashSet<>(assigned);statement(n.children.get(1));Set<String> yes=new LinkedHashSet<>(assigned);branch(end);label(no);assigned=new LinkedHashSet<>(before);if(n.children.size()>2)statement(n.children.get(2));assigned.retainAll(yes);label(end);}
            case "while"->{String start=fresh("while"),exit=fresh("exit");Set<String> before=new LinkedHashSet<>(assigned);label(start);require(expr(n.children.get(0)),Ty.BOOL,n);zeroCmp(0);bc(EQ,exit);loops.push(new Loop(exit,start));statement(n.children.get(1));loops.pop();branch(start);label(exit);assigned=before;}
            case "for"->{statement(n.children.get(0));Set<String> before=new LinkedHashSet<>(assigned);String start=fresh("for"),step=fresh("step"),exit=fresh("exit");label(start);require(expr(n.children.get(1)),Ty.BOOL,n);zeroCmp(0);bc(EQ,exit);loops.push(new Loop(exit,step));statement(n.children.get(3));loops.pop();label(step);assigned=new LinkedHashSet<>(before);statement(n.children.get(2));branch(start);label(exit);assigned=before;}
            case "foreach"->foreach(n);
            case "break","continue"->{if(loops.isEmpty())throw error(n,"loop control outside loop");branch(n.tag.equals("break")?loops.peek().exit:loops.peek().next);}
            case "return"->{if(returnLabel==null)throw error(n,"return outside function");if(n.children.isEmpty())require(Ty.VOID,expectedReturn,n);else{Ty t=expr(n.children.get(0));requireValue(t,n);require(t,expectedReturn,n);}branch(returnLabel);}
            case "empty"->{}
            default->throw error(n,"P2b native statement not implemented: "+n.tag);
        }}
        boolean returns(Node n){if(n.tag.equals("return"))return true;if(n.tag.equals("block")){for(Node c:n.children)if(returns(c))return true;}return n.tag.equals("if")&&n.children.size()==3&&returns(n.children.get(1))&&returns(n.children.get(2));}
        void function(Unit u){
            Function f=u.function;Node body=u.body;
            if(u.result!=Ty.VOID&&!returns(body))throw error(f.node,"function lacks explicit value return on all paths");
            String ret=fresh("ret");reset(ret);expectedReturn=u.result;currentClass=f.owner;label(u.label);prologue();
            for(int i=0;i<f.params.size();i++){Node p=f.params.get(i);types.put(p.value,u.args.get(i));assigned.add(p.value);st(i,29,slot(p.value,p));}
            statement(body);if(u.result!=Ty.VOID)branch("trap");label(ret);epilogue();
        }
        // A block has [byte size, allocation state, payload...].
        // Payload layout is unchanged. Metadata and the start bitmap cannot be addressed by source.
        void bitmapAddress(){
            imm(1,HEAP_START);sub(2,0,1);imm(1,8);udiv(2,2,1);
            imm(1,64);udiv(3,2,1);msub(4,3,1,2);
            imm(1,BITMAP_START);imm(5,8);madd(3,3,5,1);imm(5,1);lslv(4,5,4);
        }
        void heapRuntime(){
            label("alloc_array");
            // Fast bump path, preserving caller registers except documented scratch x3..x5.
            imm(3,(heapEnd-HEAP_START)/8-3);cmp(0,3);bc(HI,"memory_trap");
            imm(3,8);madd(4,0,3,28);addi(4,4,24);imm(5,heapEnd);cmp(4,5);bc(HI,"alloc_slow");
            sub(3,4,28);st(3,28,0);imm(3,1);st(3,28,8);st(0,28,16);addi(0,28,16);mov(28,4);addi(3,0,8);
            label("alloc_fast_zero");cmp(3,4);bc(HS,"alloc_fast_done");st(31,3,0);addi(3,3,8);branch("alloc_fast_zero");
            label("alloc_fast_done");emit(0xd65f03c0);

            // Slow path snapshots every caller register that can hold a live reference.
            // x3/x4 are scratch at this interface and may be overwritten by the stack guard.
            label("alloc_slow");subi(31,31,256);imm(3,STACK_BOTTOM);mov(4,31);cmp(4,3);bc(LO,"trap");
            for(int r=0;r<31;r++)st(r,31,r*8);
            mov(27,0);imm(3,8);madd(26,27,3,31);addi(26,26,24);
            call("find_free");zeroCmp(0);bc(NE,"alloc_reuse");
            call("collect_heap");call("find_free");zeroCmp(0);bc(NE,"alloc_reuse");
            add(4,28,26);imm(5,heapEnd);cmp(4,5);bc(HI,"memory_trap");
            mov(0,28);mov(28,4);st(26,0,0);branch("alloc_slow_init");
            label("alloc_reuse");ld(3,0,0);sub(4,3,26);imm(5,24);cmp(4,5);bc(LO,"alloc_slow_init");
            add(5,0,26);st(4,5,0);st(31,5,8);st(26,0,0);
            label("alloc_slow_init");imm(3,1);st(3,0,8);st(27,0,16);ld(4,0,0);add(4,0,4);addi(0,0,16);addi(3,0,8);
            label("alloc_slow_zero");cmp(3,4);bc(HS,"alloc_slow_done");st(31,3,0);addi(3,3,8);branch("alloc_slow_zero");
            label("alloc_slow_done");st(0,31,0);
            for(int r=0;r<31;r++)if(r!=28)ld(r,31,r*8);
            addi(31,31,256);emit(0xd65f03c0);

            // First-fit freed blocks, with x26 request size. No exposed free operation.
            label("find_free");imm(0,HEAP_START);
            label("find_loop");cmp(0,28);bc(HS,"find_none");ld(3,0,0);ld(4,0,8);zeroCmp(4);bc(NE,"find_next");cmp(3,26);bc(HS,"find_done");
            label("find_next");add(0,0,3);branch("find_loop");
            label("find_none");imm(0,0);label("find_done");emit(0xd65f03c0);

            // Conservative non-moving collector. Start bitmap is rebuilt from the
            // trusted block chain. An arbitrary integer resembling an interior pointer
            // can never cause metadata or payload writes.
            label("collect_heap");push(30);imm(19,BITMAP_START);imm(20,bitmapEnd);
            label("gc_clear_bitmap");cmp(19,20);bc(HS,"gc_build_start");st(31,19,0);addi(19,19,8);branch("gc_clear_bitmap");
            label("gc_build_start");imm(19,HEAP_START);
            label("gc_build_loop");cmp(19,28);bc(HS,"gc_roots_start");ld(20,19,0);ld(3,19,8);zeroCmp(3);bc(EQ,"gc_build_next");
            addi(0,19,16);bitmapAddress();ld(5,3,0);orReg(5,5,4);st(5,3,0);
            label("gc_build_next");add(19,19,20);branch("gc_build_loop");

            label("gc_roots_start");imm(25,MARK_START);mov(19,31);imm(20,STACK_TOP);
            label("gc_roots_loop");cmp(19,20);bc(HS,"gc_work");ld(0,19,0);call("mark_pointer");addi(19,19,8);branch("gc_roots_loop");
            label("gc_work");imm(3,MARK_START);cmp(25,3);bc(EQ,"gc_sweep_start");subi(25,25,8);ld(19,25,0);subi(20,19,16);ld(21,20,0);add(20,20,21);
            label("gc_payload");cmp(19,20);bc(HS,"gc_work");ld(0,19,0);call("mark_pointer");addi(19,19,8);branch("gc_payload");

            label("gc_sweep_start");imm(19,HEAP_START);imm(22,0);
            label("gc_sweep_loop");cmp(19,28);bc(HS,"gc_trim");ld(20,19,0);add(21,19,20);ld(3,19,8);imm(4,2);cmp(3,4);bc(NE,"gc_free_block");
            imm(3,1);st(3,19,8);imm(22,0);branch("gc_sweep_next");
            label("gc_free_block");st(31,19,8);zeroCmp(22);bc(EQ,"gc_first_free");ld(3,22,0);add(3,3,20);st(3,22,0);branch("gc_sweep_next");
            label("gc_first_free");mov(22,19);
            label("gc_sweep_next");mov(19,21);branch("gc_sweep_loop");
            label("gc_trim");zeroCmp(22);bc(EQ,"gc_done");mov(28,22);
            label("gc_done");pop(30);emit(0xd65f03c0);

            label("mark_pointer");imm(1,HEAP_START+16);cmp(0,1);bc(LO,"mark_done");cmp(0,28);bc(HS,"mark_done");
            imm(1,8);udiv(2,0,1);msub(3,2,1,0);zeroCmp(3);bc(NE,"mark_done");
            bitmapAddress();ld(5,3,0);andReg(5,5,4);zeroCmp(5);bc(EQ,"mark_done");
            subi(6,0,8);ld(7,6,0);imm(2,1);cmp(7,2);bc(NE,"mark_done");
            imm(2,2);st(2,6,0);imm(3,MARK_END);cmp(25,3);bc(HS,"memory_trap");st(0,25,0);addi(25,25,8);
            label("mark_done");emit(0xd65f03c0);
        }
        void arrayRuntime(){
            heapRuntime();
            label("array_get");ld(2,0,0);cmp(1,2);bc(HS,"memory_trap");imm(3,8);madd(0,1,3,0);ld(0,0,8);emit(0xd65f03c0);
            label("array_fill");mov(10,1);mov(11,30);call("alloc_array");ld(3,0,0);addi(4,0,8);
            label("fill_loop");zeroCmp(3);bc(EQ,"fill_done");st(10,4,0);addi(4,4,8);subi(3,3,1);branch("fill_loop");label("fill_done");mov(30,11);emit(0xd65f03c0);
            // Bounds check original index, copy immutable value, update the fresh allocation.
            label("array_set");ld(3,0,0);cmp(1,3);bc(HS,"memory_trap");mov(10,0);mov(11,30);mov(12,1);mov(13,2);mov(0,3);call("alloc_array");
            ld(3,0,0);addi(4,10,8);addi(5,0,8);
            label("copy_loop");zeroCmp(3);bc(EQ,"copy_done");ld(6,4,0);st(6,5,0);addi(4,4,8);addi(5,5,8);subi(3,3,1);branch("copy_loop");
            label("copy_done");imm(3,8);madd(4,12,3,0);st(13,4,8);mov(30,11);emit(0xd65f03c0);
            label("array_equal");ld(2,0,0);ld(3,1,0);cmp(2,3);bc(NE,"arrays_differ");addi(0,0,8);addi(1,1,8);
            label("array_eq_loop");zeroCmp(2);bc(EQ,"arrays_equal");ld(3,0,0);ld(4,1,0);cmp(3,4);bc(NE,"arrays_differ");addi(0,0,8);addi(1,1,8);subi(2,2,1);branch("array_eq_loop");
            label("arrays_differ");imm(0,0);emit(0xd65f03c0);label("arrays_equal");imm(0,1);emit(0xd65f03c0);
            label("printarray");push(30);push(0);push(19);push(20);mov(19,0);ld(20,19,0);addi(19,19,8);text("[");
            label("printarray_loop");zeroCmp(20);bc(EQ,"printarray_end");ld(0,19,0);call("printnum");addi(19,19,8);subi(20,20,1);zeroCmp(20);bc(EQ,"printarray_end");text(", ");branch("printarray_loop");
            label("printarray_end");text("]");pop(20);pop(19);pop(0);pop(30);emit(0xd65f03c0);
            label("memory_trap");text("Virel trap: collection bounds or heap capacity violation\r\n");branch("halt");
        }
        // Native equality and representation specialize by static element shape.
        Ty childType(Ty t){return t.element!=null?t.element:t.mapValue;}
        void typedArrayRuntime(){
            // Register dependencies before emitting so the helper maps remain stable.
            List<Ty> equality=new ArrayList<>(arrayEqLabels.keySet());equality.addAll(mapEqLabels.keySet());
            for(Ty t:equality)for(Ty e=childType(t);e!=null&&childType(e)!=null;e=childType(e))equalLabel(e);
            List<Ty> printers=new ArrayList<>(arrayPrintLabels.keySet());printers.addAll(mapPrintLabels.keySet());
            for(Ty t:printers)for(Ty e=childType(t);e!=null&&childType(e)!=null;e=childType(e))arrayPrintLabel(e);
            for(var entry:arrayEqLabels.entrySet()){
                Ty element=entry.getKey().element;String loop=fresh("eqloop"),no=fresh("eqno"),yes=fresh("eqyes"),done=fresh("eqdone");
                label(entry.getValue());push(30);push(0);push(1);push(19);push(20);push(21);mov(19,0);mov(20,1);
                ld(21,19,0);ld(2,20,0);cmp(21,2);bc(NE,no);addi(19,19,8);addi(20,20,8);
                label(loop);zeroCmp(21);bc(EQ,yes);ld(0,19,0);ld(1,20,0);call(element==Ty.INT?"num_equal":equalLabel(element));zeroCmp(0);bc(EQ,no);
                addi(19,19,8);addi(20,20,8);subi(21,21,1);branch(loop);
                label(no);imm(0,0);branch(done);label(yes);imm(0,1);label(done);pop(21);pop(20);pop(19);addi(31,31,32);pop(30);emit(0xd65f03c0);
            }
            for(var entry:arrayPrintLabels.entrySet()){
                Ty element=entry.getKey().element;
                String loop=fresh("printloop"),done=fresh("printdone"),limit=fresh("printlimit"),depth=fresh("printdepth"),exit=fresh("printexit");
                label(entry.getValue());push(30);push(0);push(19);push(20);push(21);push(22);push(23);
                mov(19,0);mov(21,1);mov(22,2);zeroCmp(21);bc(EQ,depth);ld(20,19,0);addi(19,19,8);imm(23,256);text("[");
                label(loop);zeroCmp(20);bc(EQ,done);zeroCmp(23);bc(EQ,limit);ld(0,19,0);
                if(element==Ty.STRING)call("print_quoted");
                else if(childType(element)!=null){subi(1,21,1);mov(2,22);call(arrayPrintLabel(element));}
                else if(element.klass!=null){subi(1,21,1);mov(2,22);call(element.klass.printLabel);}
                else printValue(element,null);
                addi(19,19,8);subi(20,20,1);subi(23,23,1);zeroCmp(20);bc(EQ,done);text(", ");branch(loop);
                label(limit);text("...");label(done);text("]");branch(exit);label(depth);text("<max depth>");
                label(exit);pop(23);pop(22);pop(21);pop(20);pop(19);pop(0);pop(30);emit(0xd65f03c0);
            }
        }
        // A map stores the word count followed by alternating string keys and values.
        // Insertion order is preserved, lookup uses immutable string content.
        void mapRuntime(){
            label("map_find");push(30);push(19);push(20);push(21);push(22);
            mov(19,0);mov(20,1);ld(21,19,0);imm(22,0);addi(19,19,8);
            label("map_find_loop");cmp(22,21);bc(HS,"map_find_none");ld(0,19,0);mov(1,20);call("array_equal");zeroCmp(0);bc(NE,"map_find_yes");addi(22,22,2);addi(19,19,16);branch("map_find_loop");
            label("map_find_none");imm(0,-1);branch("map_find_done");label("map_find_yes");mov(0,22);label("map_find_done");pop(22);pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("map_get");push(30);push(19);mov(19,0);call("map_find");zeroCmp(0);bc(MI,"map_missing");imm(1,8);madd(0,0,1,19);ld(0,0,16);pop(19);pop(30);emit(0xd65f03c0);
            label("map_contains");push(30);call("map_find");zeroCmp(0);cset(0,GE);pop(30);emit(0xd65f03c0);
            label("map_put");push(30);for(int r=19;r<=24;r++)push(r);
            mov(19,0);mov(20,1);mov(21,2);ld(22,19,0);call("map_find");mov(23,0);zeroCmp(23);bc(GE,"map_put_existing");
            mov(23,22);addi(0,22,2);branch("map_put_alloc");label("map_put_existing");mov(0,22);
            label("map_put_alloc");call("alloc_array");mov(24,0);addi(3,19,8);addi(4,24,8);
            label("map_put_copy");zeroCmp(22);bc(EQ,"map_put_store");ld(5,3,0);st(5,4,0);addi(3,3,8);addi(4,4,8);subi(22,22,1);branch("map_put_copy");
            label("map_put_store");imm(3,8);madd(4,23,3,24);st(20,4,8);st(21,4,16);mov(0,24);
            for(int r=24;r>=19;r--)pop(r);pop(30);emit(0xd65f03c0);
            label("map_remove");push(30);for(int r=19;r<=23;r++)push(r);
            mov(19,0);call("map_find");zeroCmp(0);bc(MI,"map_remove_absent");mov(20,0);ld(21,19,0);subi(0,21,2);call("alloc_array");mov(22,0);addi(3,19,8);addi(4,22,8);imm(23,0);
            label("map_remove_loop");cmp(23,21);bc(HS,"map_remove_finish");cmp(23,20);bc(EQ,"map_remove_skip");ld(5,3,0);ld(6,3,8);st(5,4,0);st(6,4,8);addi(4,4,16);
            label("map_remove_skip");addi(3,3,16);addi(23,23,2);branch("map_remove_loop");
            label("map_remove_absent");mov(22,19);label("map_remove_finish");mov(0,22);for(int r=23;r>=19;r--)pop(r);pop(30);emit(0xd65f03c0);
            label("map_project");push(30);push(19);push(20);push(21);mov(19,0);mov(20,1);ld(21,19,0);imm(3,2);udiv(21,21,3);mov(0,21);call("alloc_array");
            imm(3,8);madd(3,20,3,19);addi(3,3,8);addi(4,0,8);
            label("map_project_loop");zeroCmp(21);bc(EQ,"map_project_done");ld(5,3,0);st(5,4,0);addi(3,3,16);addi(4,4,8);subi(21,21,1);branch("map_project_loop");
            label("map_project_done");pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("map_merge");push(30);push(19);push(20);push(21);push(22);mov(19,0);mov(22,1);mov(20,22);ld(21,20,0);addi(20,20,8);
            label("map_merge_loop");zeroCmp(21);bc(EQ,"map_merge_done");mov(0,19);ld(1,20,0);ld(2,20,8);call("map_put");mov(19,0);addi(20,20,16);subi(21,21,2);branch("map_merge_loop");
            label("map_merge_done");mov(0,19);pop(22);pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("map_missing");text("Virel trap: missing map key\r\n");branch("halt");
        }
        void typedMapRuntime(){
            for(var entry:mapEqLabels.entrySet()){
                Ty v=entry.getKey().mapValue;String loop=fresh("map_eq_loop"),yes=fresh("map_eq_yes"),no=fresh("map_eq_no"),done=fresh("map_eq_done");
                label(entry.getValue());push(30);push(0);push(1);push(19);push(20);push(21);mov(19,0);mov(20,1);ld(21,19,0);ld(2,20,0);cmp(21,2);bc(NE,no);addi(20,20,8);
                label(loop);zeroCmp(21);bc(EQ,yes);mov(0,19);ld(1,20,0);call("map_find");zeroCmp(0);bc(MI,no);imm(3,8);madd(0,0,3,19);ld(0,0,16);ld(1,20,8);
                if(v==Ty.INT||v==Ty.STRING||childType(v)!=null){call(v==Ty.INT?"num_equal":equalLabel(v));zeroCmp(0);bc(EQ,no);}else{cmp(0,1);bc(NE,no);}
                addi(20,20,16);subi(21,21,2);branch(loop);label(no);imm(0,0);branch(done);label(yes);imm(0,1);label(done);pop(21);pop(20);pop(19);addi(31,31,32);pop(30);emit(0xd65f03c0);
            }
            for(var entry:mapPrintLabels.entrySet()){
                Ty v=entry.getKey().mapValue;String loop=fresh("map_print_loop"),done=fresh("map_print_done"),limit=fresh("map_print_limit"),depth=fresh("map_print_depth"),exit=fresh("map_print_exit");
                label(entry.getValue());push(30);push(0);for(int r=19;r<=23;r++)push(r);mov(19,0);mov(21,1);mov(22,2);zeroCmp(21);bc(EQ,depth);ld(20,19,0);addi(19,19,8);imm(23,256);text("{");
                label(loop);zeroCmp(20);bc(EQ,done);zeroCmp(23);bc(EQ,limit);ld(0,19,0);call("print_quoted");text(": ");ld(0,19,8);
                if(v==Ty.STRING)call("print_quoted");else if(childType(v)!=null){subi(1,21,1);mov(2,22);call(arrayPrintLabel(v));}
                else if(v.klass!=null){subi(1,21,1);mov(2,22);call(v.klass.printLabel);}else printValue(v,null);
                addi(19,19,16);subi(20,20,2);subi(23,23,1);zeroCmp(20);bc(EQ,done);text(", ");branch(loop);
                label(limit);text("...");label(done);text("}");branch(exit);label(depth);text("<max depth>");label(exit);for(int r=23;r>=19;r--)pop(r);pop(0);pop(30);emit(0xd65f03c0);
            }
        }
        // Strings have a private length/scalar layout, distinct from arrays in the type system.
        void scalarByte(int shift,int prefix,boolean continuation){
            imm(2,1L<<shift);udiv(3,11,2);
            if(continuation){imm(2,64);udiv(4,3,2);msub(3,4,2,3);}
            addi(0,3,prefix);call("putc");
        }
        void stringRuntime(){
            label("string_from_cp");imm(3,0x10ffff);cmp(0,3);bc(HI,"unicode_trap");
            imm(3,0xd800);cmp(0,3);bc(LO,"scalar_valid");imm(3,0xdfff);cmp(0,3);bc(HI,"scalar_valid");branch("unicode_trap");
            label("scalar_valid");mov(1,0);imm(0,1);branch("array_fill");

            // Concatenate the left x1 and right x0 immutable scalar sequences.
            label("string_concat");mov(10,1);mov(12,0);mov(11,30);ld(13,10,0);ld(14,12,0);add(0,13,14);call("alloc_array");
            addi(3,0,8);addi(10,10,8);addi(12,12,8);
            label("concat_left");zeroCmp(13);bc(EQ,"concat_right");ld(4,10,0);st(4,3,0);addi(10,10,8);addi(3,3,8);subi(13,13,1);branch("concat_left");
            label("concat_right");zeroCmp(14);bc(EQ,"concat_done");ld(4,12,0);st(4,3,0);addi(12,12,8);addi(3,3,8);subi(14,14,1);branch("concat_right");
            label("concat_done");mov(30,11);emit(0xd65f03c0);

            // x0 source, x1 start, x2 exclusive end. Unsigned comparisons also reject negatives.
            label("string_slice");ld(3,0,0);cmp(2,3);bc(HI,"memory_trap");cmp(1,2);bc(HI,"memory_trap");
            // Preserve the exact source allocation root across collection.
            push(0);imm(3,8);madd(10,1,3,0);addi(10,10,8);sub(12,2,1);mov(11,30);mov(0,12);call("alloc_array");pop(14);addi(3,0,8);
            label("slice_loop");zeroCmp(12);bc(EQ,"slice_done");ld(4,10,0);st(4,3,0);addi(10,10,8);addi(3,3,8);subi(12,12,1);branch("slice_loop");
            label("slice_done");mov(30,11);emit(0xd65f03c0);

            // Search scalar sequences, including empty needle, with bounded comparisons.
            label("string_index_of");ld(2,0,0);ld(3,1,0);cmp(3,2);bc(HI,"str_notfound");sub(4,2,3);imm(5,0);
            addi(0,0,8);addi(1,1,8);imm(2,8);
            label("str_search_outer");cmp(5,4);bc(HI,"str_notfound");madd(6,5,2,0);mov(7,1);mov(8,3);
            label("str_search_inner");zeroCmp(8);bc(EQ,"str_found");ld(9,6,0);ld(10,7,0);cmp(9,10);bc(NE,"str_search_next");addi(6,6,8);addi(7,7,8);subi(8,8,1);branch("str_search_inner");
            label("str_search_next");addi(5,5,1);branch("str_search_outer");
            label("str_found");mov(0,5);emit(0xd65f03c0);label("str_notfound");imm(0,-1);emit(0xd65f03c0);

            // Decimal conversion via unsigned magnitude, including signed i64 minimum.
            label("int_to_string");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"num_string_box");asr1(0,0);branch("raw_to_string");label("num_string_box");ld(2,0,0);zeroCmp(2);bc(EQ,"rat_to_string");branch("big_to_string");label("raw_to_string");mov(10,0);mov(11,30);imm(12,0);zeroCmp(10);bc(GE,"intstr_magnitude");sub(10,31,10);imm(12,1);
            label("intstr_magnitude");imm(13,1);mov(14,10);imm(6,10);
            label("intstr_count");udiv(14,14,6);zeroCmp(14);bc(EQ,"intstr_alloc");addi(13,13,1);branch("intstr_count");
            label("intstr_alloc");add(0,13,12);call("alloc_array");ld(14,0,0);imm(3,8);madd(14,14,3,0);imm(6,10);
            label("intstr_fill");udiv(7,10,6);msub(8,7,6,10);addi(8,8,'0');st(8,14,0);mov(10,7);subi(14,14,8);subi(13,13,1);zeroCmp(13);bc(NE,"intstr_fill");
            zeroCmp(12);bc(EQ,"intstr_done");imm(8,'-');st(8,0,8);label("intstr_done");mov(30,11);emit(0xd65f03c0);

            label("putcp");imm(2,0x80);cmp(0,2);bc(HS,"utf_multibyte");branch("putc");
            label("utf_multibyte");mov(11,0);mov(14,30);imm(2,0x800);cmp(11,2);bc(HS,"utf_three_or_four");
            scalarByte(6,0xc0,false);branch("utf_last");
            label("utf_three_or_four");imm(2,0x10000);cmp(11,2);bc(HS,"utf_four");
            scalarByte(12,0xe0,false);branch("utf_penultimate");
            label("utf_four");scalarByte(18,0xf0,false);scalarByte(12,0x80,true);
            label("utf_penultimate");scalarByte(6,0x80,true);
            label("utf_last");scalarByte(0,0x80,true);mov(30,14);emit(0xd65f03c0);
            label("printstring");push(30);push(19);push(20);mov(19,0);ld(20,19,0);addi(19,19,8);
            label("printstring_loop");zeroCmp(20);bc(EQ,"printstring_done");ld(0,19,0);call("putcp");addi(19,19,8);subi(20,20,1);branch("printstring_loop");
            label("printstring_done");pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("unicode_trap");text("Virel trap: invalid Unicode scalar\r\n");branch("halt");
        }
        // Tagged compact integer or hidden [sign, count, base-2^32 limbs].
        // All boxed values published to source are normalized and immutable.
        void asr1(int d,int n){emit(0x9341fc00|(n<<5)|d);}
        void numberRuntime(){
            label("num_encode");imm(1,-(1L<<62));cmp(0,1);bc(LT,"num_box_raw");imm(1,(1L<<62)-1);cmp(0,1);bc(GT,"num_box_raw");
            add(0,0,0);addi(0,0,1);emit(0xd65f03c0);
            label("num_box");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"num_box_done");asr1(0,0);
            label("num_box_raw");push(30);push(19);push(20);mov(19,0);imm(20,1);zeroCmp(19);bc(GE,"num_box_mag");imm(20,-1);sub(19,31,19);
            label("num_box_mag");imm(0,3);call("alloc_array");st(20,0,0);imm(1,0xffffffffL);andReg(2,19,1);st(2,0,16);imm(1,1L<<32);udiv(2,19,1);st(2,0,24);zeroCmp(2);cset(1,NE);addi(1,1,1);st(1,0,8);
            pop(20);pop(19);pop(30);label("num_box_done");emit(0xd65f03c0);
            label("num_index");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"memory_trap");asr1(0,0);emit(0xd65f03c0);
            label("num_cp");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"unicode_trap");asr1(0,0);emit(0xd65f03c0);
            // Trim a fresh magnitude, then compact when it fits the tagged range.
            label("num_normalize");ld(2,0,8);
            label("num_trim");zeroCmp(2);bc(EQ,"num_norm_zero");subi(3,2,1);imm(4,8);madd(3,3,4,0);ld(4,3,16);zeroCmp(4);bc(NE,"num_trim_done");subi(2,2,1);branch("num_trim");
            label("num_trim_done");st(2,0,8);imm(3,2);cmp(2,3);bc(HI,"num_norm_done");ld(1,0,0);ld(3,0,16);imm(4,1);cmp(2,4);bc(EQ,"num_norm_mag");
            ld(4,0,24);imm(5,1L<<32);madd(3,4,5,3);
            label("num_norm_mag");imm(4,(1L<<62)-1);zeroCmp(1);bc(GE,"num_norm_check");addi(4,4,1);
            label("num_norm_check");cmp(3,4);bc(HI,"num_norm_done");zeroCmp(1);bc(GE,"num_norm_encode");sub(3,31,3);
            label("num_norm_encode");add(0,3,3);addi(0,0,1);branch("num_norm_done");
            label("num_norm_zero");imm(0,1);label("num_norm_done");emit(0xd65f03c0);

            // x1 left, x0 right; magnitude comparison returns -1/0/1, without allocating.
            label("num_cmp_mag");ld(2,1,8);ld(3,0,8);cmp(2,3);bc(HI,"num_cmp_gt");bc(LO,"num_cmp_lt");
            label("num_cmp_loop");zeroCmp(2);bc(EQ,"num_cmp_eq");subi(2,2,1);imm(3,8);madd(4,2,3,1);madd(5,2,3,0);ld(4,4,16);ld(5,5,16);cmp(4,5);bc(HI,"num_cmp_gt");bc(LO,"num_cmp_lt");branch("num_cmp_loop");
            label("num_cmp_gt");imm(0,1);emit(0xd65f03c0);label("num_cmp_lt");imm(0,-1);emit(0xd65f03c0);label("num_cmp_eq");imm(0,0);emit(0xd65f03c0);
            label("int_compare");imm(2,1);andReg(3,0,2);andReg(4,1,2);zeroCmp(3);bc(EQ,"num_compare_right_box");zeroCmp(4);bc(EQ,"num_compare_left_only");
            cmp(1,0);bc(GT,"num_cmp_gt");bc(LT,"num_cmp_lt");branch("num_cmp_eq");
            label("num_compare_left_only");ld(0,1,0);emit(0xd65f03c0);
            label("num_compare_right_box");zeroCmp(4);bc(EQ,"num_compare_both_box");ld(0,0,0);sub(0,31,0);emit(0xd65f03c0);
            label("num_compare_both_box");ld(2,1,0);ld(3,0,0);cmp(2,3);bc(EQ,"num_compare_same_sign");mov(0,2);emit(0xd65f03c0);
            label("num_compare_same_sign");push(30);push(2);call("num_cmp_mag");pop(2);zeroCmp(2);bc(GE,"num_compare_result");sub(0,31,0);
            label("num_compare_result");pop(30);emit(0xd65f03c0);
            label("num_equal");push(30);call("num_compare");zeroCmp(0);cset(0,EQ);pop(30);emit(0xd65f03c0);
            bigAddRuntime();bigMultiplyRuntime();bigStringRuntime();bigDivisionRuntime();bigPowerRuntime();rationalRuntime();bitwiseRuntime();shiftRuntime();
        }
        void saveBig(){push(30);for(int r=19;r<=27;r++)push(r);}
        void restoreBig(){for(int r=27;r>=19;r--)pop(r);pop(30);emit(0xd65f03c0);}
        // x1 left, x0 right, x2=0 add / 1 subtract.
        void bigAddRuntime(){
            label("int_addsub");imm(3,1);andReg(4,0,3);andReg(5,1,3);andReg(4,4,5);zeroCmp(4);bc(EQ,"num_add_big");
            asr1(3,1);asr1(4,0);zeroCmp(2);bc(NE,"num_sub_small");add(0,3,4);branch("num_encode");
            label("num_sub_small");sub(0,3,4);branch("num_encode");
            label("num_add_big");saveBig();mov(19,1);mov(20,0);mov(27,2);mov(0,19);call("num_box");mov(19,0);mov(0,20);call("num_box");mov(20,0);
            ld(21,19,0);ld(22,20,0);zeroCmp(27);bc(EQ,"num_add_sign");sub(22,31,22);
            label("num_add_sign");ld(23,19,8);ld(24,20,8);cmp(21,22);bc(NE,"num_sub_mag");
            mov(26,23);cmp(23,24);bc(HS,"num_add_max");mov(26,24);label("num_add_max");addi(26,26,1);addi(0,26,1);call("alloc_array");mov(25,0);st(21,25,0);st(26,25,8);imm(26,0);imm(27,0);
            label("num_add_loop");ld(9,25,8);cmp(26,9);bc(HS,"num_add_finish");imm(10,0);imm(11,0);imm(12,8);
            cmp(26,23);bc(HS,"num_add_skip_a");madd(13,26,12,19);ld(10,13,16);label("num_add_skip_a");
            cmp(26,24);bc(HS,"num_add_skip_b");madd(13,26,12,20);ld(11,13,16);label("num_add_skip_b");
            add(10,10,11);add(10,10,27);imm(13,1L<<32);udiv(27,10,13);imm(13,0xffffffffL);andReg(10,10,13);madd(13,26,12,25);st(10,13,16);addi(26,26,1);branch("num_add_loop");

            label("num_sub_mag");mov(1,19);mov(0,20);call("num_cmp_mag");zeroCmp(0);bc(EQ,"num_add_zero");bc(GT,"num_sub_ordered");
            mov(3,19);mov(19,20);mov(20,3);mov(3,23);mov(23,24);mov(24,3);mov(21,22);
            label("num_sub_ordered");addi(0,23,1);call("alloc_array");mov(25,0);st(21,25,0);st(23,25,8);imm(26,0);imm(27,0);
            label("num_sub_loop");cmp(26,23);bc(HS,"num_add_finish");imm(12,8);madd(13,26,12,19);ld(10,13,16);imm(11,0);
            cmp(26,24);bc(HS,"num_sub_skip_b");madd(13,26,12,20);ld(11,13,16);label("num_sub_skip_b");
            sub(10,10,11);sub(10,10,27);zeroCmp(10);cset(27,MI);bc(GE,"num_sub_digit");imm(13,1L<<32);add(10,10,13);label("num_sub_digit");madd(13,26,12,25);st(10,13,16);addi(26,26,1);branch("num_sub_loop");
            label("num_add_zero");imm(0,1);branch("num_add_return");
            label("num_add_finish");mov(0,25);call("num_normalize");label("num_add_return");restoreBig();
        }
        void bigMultiplyRuntime(){
            label("int_mul");imm(2,1);cmp(0,2);bc(EQ,"int_mul_zero");cmp(1,2);bc(EQ,"int_mul_zero");imm(2,3);cmp(0,2);bc(EQ,"int_mul_left");cmp(1,2);bc(EQ,"int_mul_right");imm(2,1);andReg(3,0,2);andReg(4,1,2);andReg(3,3,4);zeroCmp(3);bc(EQ,"num_mul_big");
            asr1(2,1);asr1(3,0);madd(4,2,3,31);emit(0x9b407c00|(3<<16)|(2<<5)|5);emit(0x937ffc00|(4<<5)|6);cmp(5,6);bc(NE,"num_mul_big");mov(0,4);branch("num_encode");
            label("num_mul_big");saveBig();mov(19,1);mov(20,0);mov(0,19);call("num_box");mov(19,0);mov(0,20);call("num_box");mov(20,0);
            ld(21,19,8);ld(22,20,8);ld(3,19,0);ld(4,20,0);madd(23,3,4,31);
            add(0,21,22);addi(0,0,1);call("alloc_array");mov(24,0);st(23,24,0);add(3,21,22);st(3,24,8);imm(25,0);
            label("num_mul_outer");cmp(25,21);bc(HS,"num_mul_done");imm(7,8);madd(8,25,7,19);ld(8,8,16);imm(26,0);imm(27,0);
            label("num_mul_inner");cmp(26,22);bc(HS,"num_mul_carry");madd(9,26,7,20);ld(10,9,16);add(11,25,26);madd(9,11,7,24);ld(11,9,16);
            madd(12,8,10,11);add(12,12,27);imm(13,1L<<32);udiv(27,12,13);imm(13,0xffffffffL);andReg(12,12,13);st(12,9,16);addi(26,26,1);branch("num_mul_inner");
            label("num_mul_carry");add(11,25,22);madd(9,11,7,24);st(27,9,16);addi(25,25,1);branch("num_mul_outer");
            label("num_mul_done");mov(0,24);call("num_normalize");restoreBig();label("int_mul_zero");imm(0,1);emit(0xd65f03c0);label("int_mul_left");mov(0,1);label("int_mul_right");emit(0xd65f03c0);
        }
        void bigStringRuntime(){
            label("print_big_num");push(30);call("int_to_string");call("printstring");pop(30);emit(0xd65f03c0);
            label("big_to_string");saveBig();mov(19,0);ld(20,19,8);ld(21,19,0);mov(0,20);call("alloc_array");mov(22,0);imm(25,0);
            label("big_str_copy");cmp(25,20);bc(HS,"big_str_alloc");imm(3,8);madd(4,25,3,19);ld(5,4,16);madd(4,25,3,22);st(5,4,8);addi(25,25,1);branch("big_str_copy");
            label("big_str_alloc");imm(3,10);madd(0,20,3,31);addi(0,0,1);call("alloc_array");mov(23,0);imm(24,0);
            label("big_str_next");mov(25,20);imm(26,0);
            label("big_str_div");zeroCmp(25);bc(EQ,"big_str_digit");subi(25,25,1);imm(3,8);madd(4,25,3,22);ld(5,4,8);imm(6,1L<<32);madd(5,26,6,5);imm(6,10);udiv(7,5,6);msub(26,7,6,5);st(7,4,8);branch("big_str_div");
            label("big_str_digit");addi(26,26,'0');imm(3,8);madd(4,24,3,23);st(26,4,8);addi(24,24,1);
            label("big_str_trim");zeroCmp(20);bc(EQ,"big_str_sign");subi(3,20,1);imm(4,8);madd(3,3,4,22);ld(4,3,8);zeroCmp(4);bc(NE,"big_str_next");subi(20,20,1);branch("big_str_trim");
            label("big_str_sign");zeroCmp(21);bc(GE,"big_str_reverse");imm(3,8);madd(4,24,3,23);imm(5,'-');st(5,4,8);addi(24,24,1);
            label("big_str_reverse");st(24,23,0);imm(25,0);subi(26,24,1);
            label("big_str_reverse_loop");cmp(25,26);bc(HS,"big_str_done");imm(3,8);madd(4,25,3,23);madd(5,26,3,23);ld(6,4,8);ld(7,5,8);st(7,4,8);st(6,5,8);addi(25,25,1);subi(26,26,1);branch("big_str_reverse_loop");
            label("big_str_done");mov(0,23);restoreBig();
        }
        // Binary long division using private mutable quotient/remainder magnitudes.
        // Source remainder retains the bootstrap's nonnegative-operand restriction.
        void bigDivisionRuntime(){
            label("int_divrem");imm(3,1);cmp(0,3);bc(EQ,"trap");andReg(4,0,3);andReg(5,1,3);andReg(4,4,5);zeroCmp(4);bc(EQ,"num_div_big");
            asr1(3,1);asr1(4,0);imm(7,1);cmp(2,7);bc(NE,"num_div_small_calc");zeroCmp(3);bc(MI,"trap");zeroCmp(4);bc(MI,"trap");
            label("num_div_small_calc");emit(0x9ac00c00|(4<<16)|(3<<5)|5);msub(6,5,4,3);imm(7,1);cmp(2,7);bc(EQ,"num_rem_small");zeroCmp(6);bc(EQ,"num_div_small_exact");imm(7,2);cmp(2,7);bc(NE,"trap");imm(0,0);emit(0xd65f03c0);label("num_div_small_exact");mov(0,5);branch("num_encode");
            label("num_rem_small");mov(0,6);branch("num_encode");
            label("num_div_big");saveBig();mov(19,1);mov(20,0);mov(26,2);mov(0,19);call("num_box");mov(19,0);mov(0,20);call("num_box");mov(20,0);
            ld(21,19,8);ld(22,20,8);ld(3,19,0);ld(4,20,0);imm(5,1);cmp(26,5);bc(NE,"num_div_alloc");zeroCmp(3);bc(MI,"trap");zeroCmp(4);bc(MI,"trap");
            label("num_div_alloc");addi(0,21,1);call("alloc_array");mov(23,0);ld(3,19,0);ld(4,20,0);madd(3,3,4,31);st(3,23,0);st(21,23,8);
            addi(27,22,1);addi(0,27,1);call("alloc_array");mov(24,0);imm(3,1);st(3,24,0);st(27,24,8);imm(3,32);madd(25,21,3,31);
            label("num_div_bit");zeroCmp(25);bc(EQ,"num_div_finish");subi(25,25,1);
            imm(3,32);udiv(4,25,3);msub(5,4,3,25);imm(6,8);madd(4,4,6,19);ld(4,4,16);imm(6,1);lslv(5,6,5);andReg(4,4,5);zeroCmp(4);cset(7,NE);imm(8,0);
            label("num_div_shift");cmp(8,27);bc(HS,"num_div_compare_start");imm(3,8);madd(9,8,3,24);ld(10,9,16);add(10,10,10);add(10,10,7);imm(11,1L<<32);udiv(7,10,11);imm(12,0xffffffffL);andReg(10,10,12);st(10,9,16);addi(8,8,1);branch("num_div_shift");
            label("num_div_compare_start");mov(8,27);
            label("num_div_compare");zeroCmp(8);bc(EQ,"num_div_sub_start");subi(8,8,1);imm(3,8);madd(9,8,3,24);ld(10,9,16);imm(11,0);cmp(8,22);bc(HS,"num_div_cmp_digit");madd(9,8,3,20);ld(11,9,16);
            label("num_div_cmp_digit");cmp(10,11);bc(HI,"num_div_sub_start");bc(LO,"num_div_bit");branch("num_div_compare");
            label("num_div_sub_start");imm(8,0);imm(7,0);
            label("num_div_sub");cmp(8,27);bc(HS,"num_div_set_bit");imm(3,8);madd(9,8,3,24);ld(10,9,16);imm(11,0);cmp(8,22);bc(HS,"num_div_sub_digit");madd(12,8,3,20);ld(11,12,16);
            label("num_div_sub_digit");sub(10,10,11);sub(10,10,7);zeroCmp(10);cset(7,MI);bc(GE,"num_div_sub_store");imm(11,1L<<32);add(10,10,11);label("num_div_sub_store");st(10,9,16);addi(8,8,1);branch("num_div_sub");
            label("num_div_set_bit");imm(3,32);udiv(4,25,3);msub(5,4,3,25);imm(6,1);lslv(5,6,5);imm(6,8);madd(4,4,6,23);ld(7,4,16);orReg(7,7,5);st(7,4,16);branch("num_div_bit");
            label("num_div_finish");imm(3,1);cmp(26,3);bc(EQ,"num_div_remainder");imm(8,0);
            label("num_div_exact");cmp(8,27);bc(HS,"num_div_quotient");imm(3,8);madd(4,8,3,24);ld(5,4,16);zeroCmp(5);bc(NE,"num_div_inexact");addi(8,8,1);branch("num_div_exact");
            label("num_div_quotient");mov(0,23);branch("num_div_normalize");label("num_div_remainder");mov(0,24);branch("num_div_normalize");
            label("num_div_inexact");imm(3,2);cmp(26,3);bc(NE,"trap");imm(0,0);branch("num_div_return");label("num_div_normalize");call("num_normalize");label("num_div_return");restoreBig();
        }
        // Integer exponentiation by squaring. Oversized nontrivial exponents
        // cannot produce a result within the configured finite heap.
        void bigPowerRuntime(){
            label("int_pow");imm(2,1);cmp(0,2);bc(EQ,"num_pow_one");andReg(3,0,2);zeroCmp(3);bc(EQ,"num_pow_boxed_exp");asr1(3,0);zeroCmp(3);bc(MI,"trap");branch("num_pow_trivial");
            label("num_pow_boxed_exp");ld(3,0,0);zeroCmp(3);bc(MI,"trap");
            label("num_pow_trivial");imm(3,1);cmp(1,3);bc(EQ,"num_pow_zero");imm(3,3);cmp(1,3);bc(EQ,"num_pow_one");imm(3,-1);cmp(1,3);bc(NE,"num_pow_general");
            imm(2,1);andReg(3,0,2);zeroCmp(3);bc(EQ,"num_pow_parity_box");asr1(3,0);branch("num_pow_parity");label("num_pow_parity_box");ld(3,0,16);
            label("num_pow_parity");andReg(3,3,2);zeroCmp(3);bc(EQ,"num_pow_one");imm(0,-1);emit(0xd65f03c0);
            label("num_pow_zero");imm(0,1);emit(0xd65f03c0);label("num_pow_one");imm(0,3);emit(0xd65f03c0);
            label("num_pow_general");imm(2,1);andReg(3,0,2);zeroCmp(3);bc(EQ,"memory_trap");asr1(0,0);imm(3,((heapEnd-HEAP_START)/8)*32);cmp(0,3);bc(HI,"memory_trap");
            push(30);push(19);push(20);push(21);mov(19,1);mov(20,0);imm(21,3);
            label("num_pow_loop");zeroCmp(20);bc(EQ,"num_pow_done");imm(3,1);andReg(4,20,3);zeroCmp(4);bc(EQ,"num_pow_half");mov(0,19);mov(1,21);call("num_mul");mov(21,0);
            label("num_pow_half");imm(3,2);udiv(20,20,3);zeroCmp(20);bc(EQ,"num_pow_done");mov(0,19);mov(1,19);call("num_mul");mov(19,0);branch("num_pow_loop");
            label("num_pow_done");mov(0,21);pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
        }
        // Rational payloads use a discriminator 0 followed by canonical integer numerator
        // and denominator, whereas wide integer payloads have sign +1/-1.
        void ifRat(int r,String dest){
            String no=fresh("not_fraction");imm(3,1);andReg(4,r,3);zeroCmp(4);bc(NE,no);ld(4,r,0);zeroCmp(4);bc(EQ,dest);label(no);
        }
        void rationalRuntime(){
            label("num_addsub");ifRat(0,"rat_binary");ifRat(1,"rat_binary");branch("int_addsub");
            label("num_mul");ifRat(0,"rat_multiply");ifRat(1,"rat_multiply");branch("int_mul");label("rat_multiply");imm(2,2);branch("rat_binary");
            label("num_divrem");zeroCmp(2);bc(NE,"num_mod_only");ifRat(0,"rat_divide");ifRat(1,"rat_divide");
            imm(3,1);cmp(0,3);bc(EQ,"trap");andReg(4,0,3);andReg(5,1,3);andReg(4,4,5);zeroCmp(4);bc(EQ,"rat_integer_div");
            asr1(3,1);asr1(4,0);emit(0x9ac00c00|(4<<16)|(3<<5)|5);msub(6,5,4,3);zeroCmp(6);bc(NE,"rat_integer_div");mov(0,5);branch("num_encode");
            label("rat_integer_div");mov(3,0);mov(0,1);mov(1,3);branch("rat_make");
            label("num_mod_only");ifRat(0,"trap");ifRat(1,"trap");branch("int_divrem");
            label("rat_divide");imm(2,3);branch("rat_binary");
            label("rat_split");ifRat(0,"rat_split_pair");imm(1,3);emit(0xd65f03c0);
            label("rat_split_pair");ld(1,0,16);ld(0,0,8);emit(0xd65f03c0);

            // rat_make(x0 numerator, x1 denominator) canonicalizes sign and gcd.
            label("rat_make");saveBig();mov(19,0);mov(20,1);imm(3,1);cmp(20,3);bc(EQ,"trap");cmp(19,3);bc(EQ,"rat_make_zero");
            mov(1,20);imm(0,1);call("int_compare");zeroCmp(0);bc(GE,"rat_make_sign_ok");
            imm(1,1);mov(0,19);imm(2,1);call("int_addsub");mov(19,0);imm(1,1);mov(0,20);imm(2,1);call("int_addsub");mov(20,0);
            label("rat_make_sign_ok");imm(3,3);cmp(20,3);bc(EQ,"rat_make_integer");
            mov(1,19);mov(0,20);imm(2,2);call("int_divrem");zeroCmp(0);bc(NE,"rat_make_done");
            mov(1,19);imm(0,1);call("int_compare");zeroCmp(0);bc(GE,"rat_gcd_positive");
            imm(1,1);mov(0,19);imm(2,1);call("int_addsub");mov(21,0);branch("rat_gcd_start");
            label("rat_gcd_positive");mov(21,19);
            label("rat_gcd_start");mov(22,20);
            label("rat_gcd_loop");imm(3,1);cmp(22,3);bc(EQ,"rat_gcd_done");mov(1,21);mov(0,22);imm(2,1);call("int_divrem");mov(21,22);mov(22,0);branch("rat_gcd_loop");
            label("rat_gcd_done");imm(3,3);cmp(21,3);bc(EQ,"rat_make_alloc");
            mov(1,19);mov(0,21);imm(2,0);call("int_divrem");mov(19,0);mov(1,20);mov(0,21);imm(2,0);call("int_divrem");mov(20,0);
            imm(3,3);cmp(20,3);bc(EQ,"rat_make_integer");
            label("rat_make_alloc");imm(0,2);call("alloc_array");st(31,0,0);st(19,0,8);st(20,0,16);branch("rat_make_done");
            label("rat_make_zero");imm(0,1);branch("rat_make_done");label("rat_make_integer");mov(0,19);label("rat_make_done");restoreBig();

            label("rat_binary");saveBig();mov(24,0);mov(23,2);mov(0,1);call("rat_split");mov(19,0);mov(20,1);mov(0,24);call("rat_split");mov(21,0);mov(22,1);
            imm(3,2);cmp(23,3);bc(EQ,"rat_binary_mul");bc(HI,"rat_binary_div");
            mov(1,19);mov(0,22);call("int_mul");mov(24,0);mov(1,21);mov(0,20);call("int_mul");mov(1,24);mov(2,23);call("int_addsub");mov(24,0);mov(1,20);mov(0,22);call("int_mul");branch("rat_binary_make");
            label("rat_binary_mul");mov(1,19);mov(0,21);call("int_mul");mov(24,0);mov(1,20);mov(0,22);call("int_mul");branch("rat_binary_make");
            label("rat_binary_div");mov(1,19);mov(0,22);call("int_mul");mov(24,0);mov(1,20);mov(0,21);call("int_mul");
            label("rat_binary_make");mov(1,0);mov(0,24);call("rat_make");restoreBig();

            label("num_compare");ifRat(0,"rat_compare");ifRat(1,"rat_compare");branch("int_compare");
            label("rat_compare");saveBig();mov(24,0);mov(0,1);call("rat_split");mov(19,0);mov(20,1);mov(0,24);call("rat_split");mov(21,0);mov(22,1);
            mov(1,19);mov(0,22);call("int_mul");mov(24,0);mov(1,21);mov(0,20);call("int_mul");mov(1,24);call("int_compare");restoreBig();

            label("num_pow");ifRat(0,"trap");ifRat(1,"rat_power");
            imm(2,1);andReg(3,0,2);zeroCmp(3);bc(EQ,"rat_pow_check_box");asr1(3,0);branch("rat_pow_check_sign");label("rat_pow_check_box");ld(3,0,0);
            label("rat_pow_check_sign");zeroCmp(3);bc(MI,"rat_power");branch("int_pow");
            label("rat_power");saveBig();mov(21,0);mov(0,1);call("rat_split");mov(19,0);mov(20,1);
            mov(1,21);imm(0,1);call("int_compare");zeroCmp(0);bc(GE,"rat_power_positive");
            imm(1,1);mov(0,21);imm(2,1);call("int_addsub");mov(21,0);mov(3,19);mov(19,20);mov(20,3);
            label("rat_power_positive");mov(1,19);mov(0,21);call("int_pow");mov(22,0);mov(1,20);mov(0,21);call("int_pow");mov(1,0);mov(0,22);call("rat_make");restoreBig();

            label("rat_to_string");push(30);push(19);push(20);push(21);ld(19,0,8);ld(20,0,16);mov(0,19);call("int_to_string");mov(21,0);imm(0,'/');call("string_from_cp");mov(1,21);call("string_concat");mov(21,0);mov(0,20);call("int_to_string");mov(1,21);call("string_concat");pop(21);pop(20);pop(19);pop(30);emit(0xd65f03c0);
        }
        void xorReg(int d,int n,int m){emit(0xca000000|(m<<16)|(n<<5)|d);}
        void asrv(int d,int n,int m){emit(0x9ac02800|(m<<16)|(n<<5)|d);}
        void bitwiseRuntime(){
            label("num_bit_not");ifRat(0,"trap");imm(1,-1);imm(2,1);branch("int_addsub");
            label("num_bitwise");ifRat(0,"trap");ifRat(1,"trap");imm(3,1);andReg(4,0,3);andReg(5,1,3);andReg(4,4,5);zeroCmp(4);bc(EQ,"num_bits_big");
            asr1(3,1);asr1(4,0);zeroCmp(2);bc(EQ,"num_bits_small_and");imm(5,1);cmp(2,5);bc(EQ,"num_bits_small_or");xorReg(0,3,4);branch("num_encode");
            label("num_bits_small_and");andReg(0,3,4);branch("num_encode");label("num_bits_small_or");orReg(0,3,4);branch("num_encode");
            // Convert each limb to sign-extended two's complement, operate, then
            // convert the fresh result back to normalized signed magnitude.
            label("num_bits_big");saveBig();mov(19,1);mov(20,0);mov(27,2);mov(0,19);call("num_box");mov(19,0);mov(0,20);call("num_box");mov(20,0);
            ld(21,19,0);ld(22,20,0);ld(23,19,8);ld(24,20,8);mov(26,23);cmp(23,24);bc(HS,"num_bits_len");mov(26,24);
            label("num_bits_len");addi(26,26,1);addi(0,26,1);call("alloc_array");mov(25,0);imm(3,1);st(3,25,0);st(26,25,8);
            imm(8,0);imm(9,1);imm(10,1);imm(12,0xffffffffL);imm(13,1L<<32);
            label("num_bits_loop");cmp(8,26);bc(HS,"num_bits_sign");imm(14,0);imm(15,0);imm(3,8);
            cmp(8,23);bc(HS,"num_bits_a_mag");madd(4,8,3,19);ld(14,4,16);label("num_bits_a_mag");zeroCmp(21);bc(GE,"num_bits_b_load");
            xorReg(14,14,12);add(14,14,9);udiv(9,14,13);andReg(14,14,12);
            label("num_bits_b_load");cmp(8,24);bc(HS,"num_bits_b_mag");madd(4,8,3,20);ld(15,4,16);label("num_bits_b_mag");zeroCmp(22);bc(GE,"num_bits_op");
            xorReg(15,15,12);add(15,15,10);udiv(10,15,13);andReg(15,15,12);
            label("num_bits_op");zeroCmp(27);bc(EQ,"num_bits_and");imm(4,1);cmp(27,4);bc(EQ,"num_bits_or");xorReg(6,14,15);branch("num_bits_store");
            label("num_bits_and");andReg(6,14,15);branch("num_bits_store");label("num_bits_or");orReg(6,14,15);
            label("num_bits_store");madd(4,8,3,25);st(6,4,16);addi(8,8,1);branch("num_bits_loop");
            label("num_bits_sign");subi(8,26,1);imm(3,8);madd(4,8,3,25);ld(6,4,16);imm(4,1L<<31);cmp(6,4);bc(LO,"num_bits_done");
            imm(3,-1);st(3,25,0);imm(8,0);imm(9,1);
            label("num_bits_negate");cmp(8,26);bc(HS,"num_bits_done");imm(3,8);madd(4,8,3,25);ld(6,4,16);xorReg(6,6,12);add(6,6,9);udiv(9,6,13);andReg(6,6,12);st(6,4,16);addi(8,8,1);branch("num_bits_negate");
            label("num_bits_done");mov(0,25);call("num_normalize");restoreBig();
        }
        void shiftRuntime(){
            // x1 value, x0 count, x2=0 left / 1 arithmetic right.
            label("num_shift");ifRat(0,"trap");ifRat(1,"trap");imm(3,1);andReg(4,0,3);zeroCmp(4);bc(EQ,"num_shift_boxed_count");asr1(3,0);zeroCmp(3);bc(MI,"trap");bc(EQ,"num_shift_same");
            imm(4,1);cmp(1,4);bc(EQ,"num_shift_zero");andReg(5,1,4);zeroCmp(5);bc(EQ,"num_shift_big");
            imm(4,63);cmp(3,4);bc(HS,"num_shift_compact_far");asr1(4,1);zeroCmp(2);bc(EQ,"num_shift_small_left");
            asrv(0,4,3);branch("num_encode");
            label("num_shift_small_left");lslv(5,4,3);asrv(6,5,3);cmp(6,4);bc(NE,"num_shift_big");mov(0,5);branch("num_encode");
            label("num_shift_compact_far");zeroCmp(2);bc(NE,"num_shift_far");branch("num_shift_big");
            label("num_shift_boxed_count");ld(3,0,0);zeroCmp(3);bc(MI,"trap");imm(4,1);cmp(1,4);bc(EQ,"num_shift_zero");zeroCmp(2);bc(EQ,"memory_trap");branch("num_shift_far");
            label("num_shift_same");mov(0,1);emit(0xd65f03c0);label("num_shift_zero");imm(0,1);emit(0xd65f03c0);
            label("num_shift_far");imm(3,1);andReg(4,1,3);zeroCmp(4);bc(EQ,"num_shift_far_box");zeroCmp(1);bc(GE,"num_shift_zero");imm(0,-1);emit(0xd65f03c0);
            label("num_shift_far_box");ld(3,1,0);zeroCmp(3);bc(GE,"num_shift_zero");imm(0,-1);emit(0xd65f03c0);

            label("num_shift_big");asr1(0,0);saveBig();mov(19,1);mov(20,0);mov(21,2);mov(0,19);call("num_box");mov(19,0);ld(22,19,0);ld(23,19,8);
            imm(3,32);udiv(24,20,3);msub(25,24,3,20);zeroCmp(21);bc(NE,"num_shift_right_big");
            imm(3,((heapEnd-HEAP_START)/8)*32);cmp(20,3);bc(HI,"memory_trap");add(27,23,24);addi(27,27,1);addi(0,27,1);call("alloc_array");mov(26,0);st(22,26,0);st(27,26,8);imm(8,0);imm(9,0);imm(10,0xffffffffL);imm(11,1L<<32);
            label("num_shift_left_loop");cmp(8,23);bc(HS,"num_shift_left_carry");imm(3,8);madd(4,8,3,19);ld(5,4,16);lslv(5,5,25);andReg(6,5,10);orReg(6,6,9);udiv(9,5,11);add(4,8,24);madd(4,4,3,26);st(6,4,16);addi(8,8,1);branch("num_shift_left_loop");
            label("num_shift_left_carry");imm(3,8);add(4,23,24);madd(4,4,3,26);st(9,4,16);branch("num_shift_normalize");

            label("num_shift_right_big");cmp(24,23);bc(HS,"num_shift_right_far");sub(27,23,24);addi(27,27,1);addi(0,27,1);call("alloc_array");mov(26,0);st(22,26,0);st(27,26,8);imm(8,0);imm(9,0);
            label("num_shift_discard");cmp(9,24);bc(HS,"num_shift_discard_partial");imm(3,8);madd(4,9,3,19);ld(5,4,16);orReg(8,8,5);addi(9,9,1);branch("num_shift_discard");
            label("num_shift_discard_partial");imm(3,1);lslv(10,3,25);subi(4,10,1);imm(3,8);madd(5,24,3,19);ld(5,5,16);andReg(5,5,4);orReg(8,8,5);
            imm(9,0);imm(11,32);sub(11,11,25);imm(12,0xffffffffL);subi(13,27,1);
            label("num_shift_right_loop");cmp(9,13);bc(HS,"num_shift_right_round");imm(3,8);add(4,9,24);madd(5,4,3,19);ld(6,5,16);udiv(6,6,10);zeroCmp(25);bc(EQ,"num_shift_right_store");addi(4,4,1);cmp(4,23);bc(HS,"num_shift_right_store");madd(5,4,3,19);ld(7,5,16);lslv(7,7,11);andReg(7,7,12);orReg(6,6,7);
            label("num_shift_right_store");madd(5,9,3,26);st(6,5,16);addi(9,9,1);branch("num_shift_right_loop");
            label("num_shift_right_round");zeroCmp(22);bc(GE,"num_shift_normalize");zeroCmp(8);bc(EQ,"num_shift_normalize");imm(9,0);imm(10,1);imm(11,1L<<32);
            label("num_shift_round_loop");zeroCmp(10);bc(EQ,"num_shift_normalize");cmp(9,27);bc(HS,"num_shift_normalize");imm(3,8);madd(4,9,3,26);ld(5,4,16);add(5,5,10);udiv(10,5,11);andReg(5,5,12);st(5,4,16);addi(9,9,1);branch("num_shift_round_loop");
            label("num_shift_right_far");imm(0,1);zeroCmp(22);bc(GE,"num_shift_return");imm(0,-1);branch("num_shift_return");
            label("num_shift_normalize");mov(0,26);call("num_normalize");label("num_shift_return");restoreBig();
        }
        void loadByte(int d,int n){emit(0x39400000|(n<<5)|d);}
        void storeByte(int d,int n){emit(0x39000000|(n<<5)|d);}
        void memoryRuntime(){
            // Capability operations accept numbers, never integer-to-pointer conversions.
            label("cap_index");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"region_trap");asr1(0,0);emit(0xd65f03c0);
            label("cap_u64");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"cap_u64_box");asr1(0,0);zeroCmp(0);bc(MI,"region_trap");emit(0xd65f03c0);
            label("cap_u64_box");ld(1,0,0);imm(2,1);cmp(1,2);bc(NE,"region_trap");ld(1,0,8);imm(2,2);cmp(1,2);bc(NE,"region_trap");ld(1,0,16);ld(2,0,24);imm(3,1L<<32);madd(0,2,3,1);emit(0xd65f03c0);
            label("cap_uencode");zeroCmp(0);bc(GE,"num_encode");push(30);push(19);mov(19,0);imm(0,3);call("alloc_array");imm(1,1);st(1,0,0);imm(1,2);st(1,0,8);imm(1,0xffffffffL);andReg(2,19,1);st(2,0,16);imm(1,1L<<32);udiv(2,19,1);st(2,0,24);pop(19);pop(30);emit(0xd65f03c0);

            // Region layout [alive, byte size, aligned data offset, zeroed backing bytes].
            label("region_alloc");saveBig();mov(19,0);mov(20,1);mov(0,19);call("cap_index");mov(19,0);mov(0,20);call("cap_index");mov(20,0);
            imm(3,heapEnd-HEAP_START);cmp(19,3);bc(HI,"region_trap");imm(3,4096);cmp(20,3);bc(HI,"region_trap");zeroCmp(20);bc(EQ,"region_trap");subi(3,20,1);andReg(3,3,20);zeroCmp(3);bc(NE,"region_trap");
            add(0,19,20);addi(0,0,30);imm(3,8);udiv(0,0,3);subi(0,0,1);call("alloc_array");
            imm(3,1);st(3,0,0);st(19,0,8);add(3,0,20);addi(3,3,23);udiv(3,3,20);madd(3,3,20,31);sub(3,3,0);st(3,0,16);restoreBig();
            label("region_size");alive(0);ld(0,0,8);branch("num_encode");

            // x19 region, x20 byte offset, x21 width in bytes. Check without
            // offset+width overflow before obtaining a private address.
            label("region_bounds");alive(19);imm(3,1);cmp(21,3);bc(EQ,"region_width_ok");imm(3,2);cmp(21,3);bc(EQ,"region_width_ok");imm(3,4);cmp(21,3);bc(EQ,"region_width_ok");imm(3,8);cmp(21,3);bc(NE,"region_trap");
            label("region_width_ok");ld(3,19,8);cmp(21,3);bc(HI,"region_trap");sub(3,3,21);cmp(20,3);bc(HI,"region_trap");ld(3,19,16);add(0,19,3);add(0,0,20);emit(0xd65f03c0);
            label("region_read");saveBig();mov(19,0);mov(20,1);mov(21,2);mov(0,20);call("cap_index");mov(20,0);mov(0,21);call("cap_index");mov(21,0);call("region_bounds");
            mov(23,0);imm(22,0);imm(24,0);label("region_read_loop");zeroCmp(21);bc(EQ,"region_read_done");loadByte(3,23);lslv(3,3,24);orReg(22,22,3);addi(24,24,8);addi(23,23,1);subi(21,21,1);branch("region_read_loop");
            label("region_read_done");mov(0,22);call("cap_uencode");restoreBig();
            label("region_write");saveBig();mov(19,0);mov(20,1);mov(21,2);mov(22,3);mov(0,20);call("cap_index");mov(20,0);mov(0,21);call("cap_index");mov(21,0);mov(0,22);call("cap_u64");mov(22,0);call("region_bounds");mov(23,0);
            imm(3,8);cmp(21,3);bc(EQ,"region_write_loop");imm(4,8);madd(4,21,4,31);imm(5,1);lslv(5,5,4);cmp(22,5);bc(HS,"region_trap");
            label("region_write_loop");zeroCmp(21);bc(EQ,"region_write_done");imm(3,255);andReg(4,22,3);storeByte(4,23);imm(3,256);udiv(22,22,3);addi(23,23,1);subi(21,21,1);branch("region_write_loop");
            label("region_write_done");imm(0,0);restoreBig();
            label("print_region");alive(0);push(30);push(19);mov(19,0);text("MemoryRegion { size: ");ld(0,19,8);call("num_encode");call("printnum");text(", func read, func write, func size }");pop(19);pop(30);emit(0xd65f03c0);
            label("region_trap");text("Virel trap: memory capability bounds, alignment or width violation\r\n");branch("halt");
        }
        void hardwareRuntime(){
            // Three permanent GC roots reserved at stack top. A destroyed object
            // remains invalid even if the corresponding hardware is rediscovered.
            label("device_get");push(30);push(19);push(20);mov(19,0);
            imm(20,STACK_TOP-32);imm(3,8);madd(20,19,3,20);ld(0,20,0);zeroCmp(0);bc(EQ,"device_create");ld(3,0,0);zeroCmp(3);bc(NE,"device_return");
            label("device_create");imm(0,1);call("alloc_array");imm(3,1);st(3,0,0);st(19,0,8);st(0,20,0);
            label("device_return");pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("device_destroy");st(31,0,0);ld(3,0,8);imm(4,STACK_TOP-32);imm(5,8);madd(4,3,5,4);ld(5,4,0);cmp(5,0);bc(NE,"device_destroy_done");st(31,4,0);label("device_destroy_done");imm(0,0);emit(0xd65f03c0);

            // UARTFR is the only readable MMIO register in this capability.
            // UARTDR is write-only with an unsigned byte value and FIFO polling.
            label("uart_read");push(30);push(19);mov(19,0);mov(0,1);call("cap_index");imm(3,24);cmp(0,3);bc(NE,"hardware_trap");alive(19);imm(9,Arm64.UART);emit(0xd5033fbf);a.load32(0,9,24);emit(0xd5033fbf);call("cap_uencode");pop(19);pop(30);emit(0xd65f03c0);
            label("uart_write");push(30);push(19);push(20);mov(19,0);mov(20,2);mov(0,1);call("cap_index");zeroCmp(0);bc(NE,"hardware_trap");mov(0,20);call("cap_u64");imm(3,255);cmp(0,3);bc(HI,"hardware_trap");alive(19);emit(0xd5033fbf);call("putc");emit(0xd5033fbf);imm(0,0);pop(20);pop(19);pop(30);emit(0xd65f03c0);
            label("register_read");alive(0);ld(3,0,8);imm(4,1);cmp(3,4);bc(EQ,"register_counter");emit(0xd53be000);branch("register_value");
            label("register_counter");emit(0xd5033fdf);emit(0xd53be040);
            label("register_value");branch("cap_uencode");
            label("print_device");alive(0);push(30);ld(3,0,8);zeroCmp(3);bc(EQ,"print_uart");imm(4,1);cmp(3,4);bc(EQ,"print_counter");text("HardwareRegister { name: CNTFRQ_EL0, func read }");branch("print_device_done");
            label("print_counter");text("HardwareRegister { name: CNTVCT_EL0, func read }");branch("print_device_done");
            label("print_uart");text("UART { name: uart0, func read, func write, func receive, func readable }");
            label("print_device_done");pop(30);emit(0xd65f03c0);
            label("hardware_trap");text("Virel trap: hardware register access denied\r\n");branch("halt");
        }
        void coreRuntime(){
            label("assert_trap");text("Virel trap: assertion failed\r\n");branch("halt");
            label("number_parse_trap");text("Virel trap: invalid numeric string\r\n");branch("halt");
            label("math_abs");push(30);push(19);mov(19,0);mov(1,0);imm(0,1);call("num_compare");zeroCmp(0);mov(0,19);bc(GE,"math_abs_done");imm(1,1);imm(2,1);call("num_addsub");
            label("math_abs_done");pop(19);pop(30);emit(0xd65f03c0);
            label("math_minmax");saveBig();mov(19,0);mov(20,1);mov(21,2);call("num_compare");zeroCmp(21);bc(EQ,"math_min");zeroCmp(0);bc(GT,"math_pick_second");branch("math_pick_first");
            label("math_min");zeroCmp(0);bc(LT,"math_pick_second");label("math_pick_first");mov(0,19);branch("math_minmax_done");label("math_pick_second");mov(0,20);label("math_minmax_done");restoreBig();

            label("math_round");saveBig();mov(24,1);call("rat_split");mov(19,0);mov(20,1);imm(3,3);cmp(20,3);bc(EQ,"math_round_done");
            mov(1,19);imm(0,1);call("int_compare");mov(23,0);mov(0,19);call("math_abs");mov(19,0);
            mov(1,19);mov(0,20);imm(2,1);call("int_divrem");mov(21,0);
            mov(1,19);imm(2,1);call("int_addsub");mov(1,0);mov(0,20);imm(2,0);call("int_divrem");mov(22,0);
            imm(3,2);cmp(24,3);bc(EQ,"math_round_nearest");zeroCmp(24);bc(EQ,"math_round_floor");zeroCmp(23);bc(GT,"math_round_increment");branch("math_round_sign");
            label("math_round_floor");zeroCmp(23);bc(MI,"math_round_increment");branch("math_round_sign");
            label("math_round_nearest");mov(1,21);imm(0,5);call("int_mul");mov(1,0);mov(0,20);call("int_compare");zeroCmp(0);bc(LT,"math_round_sign");
            label("math_round_increment");mov(1,22);imm(0,3);imm(2,0);call("int_addsub");mov(22,0);
            label("math_round_sign");mov(0,22);zeroCmp(23);bc(GE,"math_round_done");imm(1,1);imm(2,1);call("int_addsub");label("math_round_done");restoreBig();

            label("math_gcd");ifRat(0,"trap");ifRat(1,"trap");saveBig();mov(19,0);mov(20,1);mov(24,2);call("math_abs");mov(19,0);mov(0,20);call("math_abs");mov(20,0);mov(22,19);mov(23,20);
            label("math_gcd_loop");imm(3,1);cmp(20,3);bc(EQ,"math_gcd_done");mov(1,19);mov(0,20);imm(2,1);call("int_divrem");mov(19,20);mov(20,0);branch("math_gcd_loop");
            label("math_gcd_done");mov(0,19);zeroCmp(24);bc(EQ,"math_gcd_return");imm(3,1);cmp(22,3);bc(EQ,"math_lcm_zero");cmp(23,3);bc(EQ,"math_lcm_zero");mov(1,22);imm(2,0);call("int_divrem");mov(1,23);call("int_mul");branch("math_gcd_return");
            label("math_lcm_zero");imm(0,1);label("math_gcd_return");restoreBig();

            // Truncated nonnegative quotient built from exact division and remainder.
            label("math_quotient");push(30);push(19);push(20);mov(19,1);mov(20,0);imm(2,1);call("int_divrem");mov(1,19);imm(2,1);call("int_addsub");mov(1,0);mov(0,20);imm(2,0);call("int_divrem");pop(20);pop(19);pop(30);emit(0xd65f03c0);
            // Newton integer square root, with exact-square test.
            label("math_isqrt_exact");saveBig();mov(19,0);mov(1,0);imm(0,1);call("int_compare");zeroCmp(0);bc(MI,"sqrt_trap");mov(1,19);imm(0,5);call("int_compare");zeroCmp(0);bc(LT,"math_isqrt_small");
            // Start near the root using the highest limb's bit length.
            mov(0,19);call("num_box");ld(3,0,8);subi(3,3,1);imm(4,8);madd(5,3,4,0);ld(5,5,16);imm(4,32);madd(6,3,4,31);imm(4,2);
            label("math_isqrt_bits");zeroCmp(5);bc(EQ,"math_isqrt_guess");addi(6,6,1);udiv(5,5,4);branch("math_isqrt_bits");
            label("math_isqrt_guess");addi(6,6,1);udiv(0,6,4);call("num_encode");imm(1,3);imm(2,0);call("num_shift");mov(20,0);
            label("math_isqrt_loop");mov(1,19);mov(0,20);call("math_quotient");mov(1,20);imm(2,0);call("int_addsub");mov(1,0);imm(0,5);call("math_quotient");mov(21,0);mov(1,21);mov(0,20);call("int_compare");zeroCmp(0);bc(GE,"math_isqrt_check");mov(20,21);branch("math_isqrt_loop");
            label("math_isqrt_check");mov(0,20);mov(1,20);call("int_mul");mov(1,19);call("int_compare");zeroCmp(0);bc(NE,"sqrt_trap");mov(0,20);branch("math_isqrt_return");label("math_isqrt_small");mov(0,19);label("math_isqrt_return");restoreBig();
            label("math_sqrt");saveBig();call("rat_split");mov(19,0);mov(20,1);call("math_isqrt_exact");mov(19,0);mov(0,20);call("math_isqrt_exact");mov(1,0);mov(0,19);call("rat_make");restoreBig();
            label("sqrt_trap");text("Virel trap: square root requires a nonnegative exact rational square\r\n");branch("halt");

            label("math_sum");saveBig();mov(19,0);ld(22,19,0);imm(20,0);imm(21,1);
            label("math_sum_loop");cmp(20,22);bc(HS,"math_sum_done");imm(3,8);madd(4,20,3,19);ld(0,4,8);mov(1,21);imm(2,0);call("num_addsub");mov(21,0);addi(20,20,1);branch("math_sum_loop");
            label("math_sum_done");mov(0,21);restoreBig();

            // Exact signed integer, finite decimal or numerator/denominator string.
            // No whitespace, exponent notation or implicit coercions.
            label("number_parse");saveBig();mov(19,0);ld(20,19,0);zeroCmp(20);bc(EQ,"number_parse_trap");imm(21,0);imm(22,1);imm(23,3);imm(24,0);imm(25,0);imm(26,0);imm(27,0);
            ld(3,19,8);imm(4,45);cmp(3,4);bc(NE,"number_parse_plus");imm(25,1);addi(21,21,1);branch("number_parse_loop");
            label("number_parse_plus");imm(4,43);cmp(3,4);bc(NE,"number_parse_loop");addi(21,21,1);
            label("number_parse_loop");cmp(21,20);bc(HS,"number_parse_end");imm(3,8);madd(4,21,3,19);ld(3,4,8);imm(4,46);cmp(3,4);bc(EQ,"number_parse_dot");imm(4,47);cmp(3,4);bc(EQ,"number_parse_slash");
            imm(4,48);cmp(3,4);bc(LO,"number_parse_trap");imm(4,57);cmp(3,4);bc(HI,"number_parse_trap");subi(3,3,48);add(3,3,3);addi(3,3,1);push(3);mov(1,22);imm(0,21);call("int_mul");mov(1,0);pop(0);imm(2,0);call("int_addsub");mov(22,0);addi(27,27,1);
            imm(3,1);cmp(24,3);bc(NE,"number_parse_next");mov(1,23);imm(0,21);call("int_mul");mov(23,0);branch("number_parse_next");
            label("number_parse_dot");zeroCmp(24);bc(NE,"number_parse_trap");zeroCmp(27);bc(EQ,"number_parse_trap");imm(24,1);imm(27,0);branch("number_parse_next");
            label("number_parse_slash");zeroCmp(24);bc(NE,"number_parse_trap");zeroCmp(27);bc(EQ,"number_parse_trap");mov(26,22);imm(22,1);imm(24,2);imm(27,0);
            label("number_parse_next");addi(21,21,1);branch("number_parse_loop");
            label("number_parse_end");zeroCmp(27);bc(EQ,"number_parse_trap");imm(3,2);cmp(24,3);bc(NE,"number_parse_sign");mov(23,22);mov(22,26);imm(3,1);cmp(23,3);bc(EQ,"number_parse_trap");
            label("number_parse_sign");mov(0,22);zeroCmp(25);bc(EQ,"number_parse_make");imm(1,1);imm(2,1);call("int_addsub");
            label("number_parse_make");mov(1,23);call("rat_make");restoreBig();
        }
        void arrayLibraryRuntime(){
            for(var entry:callbackLabels.entrySet()){
                CallbackKey key=entry.getKey();String loop=fresh("callback_loop"),next=fresh("callback_next"),done=fresh("callback_done");
                label(entry.getValue());saveBig();mov(19,0);ld(20,19,0);mov(0,20);call("alloc_array");mov(21,0);imm(22,0);imm(23,0);
                label(loop);cmp(22,20);bc(HS,done);imm(3,8);madd(4,22,3,19);ld(0,4,8);call(key.unit.label);
                if(key.filter){zeroCmp(0);bc(EQ,next);imm(3,8);madd(4,22,3,19);ld(0,4,8);}
                imm(3,8);madd(4,23,3,21);st(0,4,8);addi(23,23,1);label(next);addi(22,22,1);branch(loop);
                label(done);st(23,21,0);mov(0,21);restoreBig();
            }
            // Insert (x3=0) or remove (x3=1) a single slot in an immutable sequence.
            label("array_edit");saveBig();mov(19,0);mov(20,1);mov(21,2);mov(22,3);ld(23,19,0);cmp(20,23);bc(HI,"memory_trap");zeroCmp(22);bc(EQ,"array_edit_insert");cmp(20,23);bc(EQ,"memory_trap");subi(0,23,1);branch("array_edit_alloc");
            label("array_edit_insert");addi(0,23,1);
            label("array_edit_alloc");call("alloc_array");mov(24,0);imm(25,0);imm(26,0);
            label("array_edit_prefix");cmp(25,20);bc(HS,"array_edit_slot");imm(3,8);madd(4,25,3,19);ld(5,4,8);madd(4,26,3,24);st(5,4,8);addi(25,25,1);addi(26,26,1);branch("array_edit_prefix");
            label("array_edit_slot");zeroCmp(22);bc(NE,"array_edit_skip");imm(3,8);madd(4,26,3,24);st(21,4,8);addi(26,26,1);branch("array_edit_suffix");
            label("array_edit_skip");addi(25,25,1);
            label("array_edit_suffix");cmp(25,23);bc(HS,"array_edit_done");imm(3,8);madd(4,25,3,19);ld(5,4,8);madd(4,26,3,24);st(5,4,8);addi(25,25,1);addi(26,26,1);branch("array_edit_suffix");
            label("array_edit_done");mov(0,24);restoreBig();

            label("array_reverse");saveBig();mov(19,0);ld(20,19,0);mov(0,20);call("alloc_array");imm(21,0);mov(22,0);
            label("array_reverse_loop");cmp(21,20);bc(HS,"array_reverse_done");subi(3,20,1);sub(3,3,21);imm(4,8);madd(5,3,4,19);ld(6,5,8);madd(5,21,4,22);st(6,5,8);addi(21,21,1);branch("array_reverse_loop");
            label("array_reverse_done");mov(0,22);restoreBig();

            for(var ent:arrayFindLabels.entrySet()){
                Ty e=ent.getKey();String loop=fresh("find_loop"),yes=fresh("find_yes"),no=fresh("find_no"),done=fresh("find_done");
                label(ent.getValue());saveBig();mov(19,0);mov(20,1);imm(21,0);ld(22,19,0);
                label(loop);cmp(21,22);bc(HS,no);imm(3,8);madd(4,21,3,19);ld(0,4,8);mov(1,20);
                if(e==Ty.INT)call("num_equal");else if(e==Ty.STRING||childType(e)!=null)call(equalLabel(e));else{cmp(0,1);cset(0,EQ);}
                zeroCmp(0);bc(NE,yes);addi(21,21,1);branch(loop);
                label(yes);mov(0,21);call("num_encode");branch(done);label(no);imm(0,-1);label(done);restoreBig();
            }

            // Stable bottom-up merge sort, using two fresh buffers and exact numeric comparison.
            label("array_sort");saveBig();mov(19,0);ld(21,19,0);imm(3,2);cmp(21,3);bc(LO,"array_sort_done");imm(1,0);mov(2,21);call("string_slice");mov(19,0);mov(0,21);call("alloc_array");mov(20,0);imm(22,1);
            label("array_sort_pass");cmp(22,21);bc(HS,"array_sort_done");imm(23,0);
            label("array_sort_pair");cmp(23,21);bc(HS,"array_sort_swap");add(24,23,22);cmp(24,21);bc(LO,"array_sort_mid");mov(24,21);label("array_sort_mid");add(25,24,22);cmp(25,21);bc(LO,"array_sort_end");mov(25,21);label("array_sort_end");mov(26,23);mov(27,24);
            label("array_sort_merge");cmp(26,24);bc(HS,"array_sort_right_tail");cmp(27,25);bc(HS,"array_sort_left");imm(3,8);madd(4,26,3,19);ld(1,4,8);madd(4,27,3,19);ld(0,4,8);call("num_compare");zeroCmp(0);bc(LE,"array_sort_left");branch("array_sort_right");
            label("array_sort_right_tail");cmp(27,25);bc(HS,"array_sort_next");
            label("array_sort_right");imm(3,8);madd(4,27,3,19);ld(5,4,8);add(4,26,27);sub(4,4,24);madd(4,4,3,20);st(5,4,8);addi(27,27,1);branch("array_sort_merge");
            label("array_sort_left");imm(3,8);madd(4,26,3,19);ld(5,4,8);add(4,26,27);sub(4,4,24);madd(4,4,3,20);st(5,4,8);addi(26,26,1);branch("array_sort_merge");
            label("array_sort_next");mov(23,25);branch("array_sort_pair");
            label("array_sort_swap");mov(3,19);mov(19,20);mov(20,3);add(22,22,22);branch("array_sort_pass");
            label("array_sort_done");mov(0,19);restoreBig();
        }
        void unicodeCaseTree(List<int[]> entries,int lo,int hi){
            if(lo>=hi){emit(0xd65f03c0);return;}
            int mid=(lo+hi)>>>1;int[] pair=entries.get(mid);String diff=fresh("case_diff"),left=fresh("case_left");
            imm(1,pair[0]);cmp(0,1);bc(NE,diff);imm(0,pair[1]);emit(0xd65f03c0);label(diff);bc(LO,left);unicodeCaseTree(entries,mid+1,hi);label(left);unicodeCaseTree(entries,lo,mid);
        }
        void utfByteStore(int reg,int array,int offset){add(7,reg,reg);addi(7,7,1);imm(4,8);madd(5,offset,4,array);st(7,5,8);addi(offset,offset,1);}
        void textLibraryRuntime(){
            // Search from a raw scalar index without allocating or rescanning the prefix.
            label("string_find_from");ld(3,0,0);ld(4,1,0);cmp(4,3);bc(HI,"str_notfound");sub(5,3,4);mov(6,2);addi(0,0,8);addi(1,1,8);imm(2,8);
            label("string_find_outer");cmp(6,5);bc(HI,"str_notfound");madd(7,6,2,0);mov(8,1);mov(9,4);
            label("string_find_inner");zeroCmp(9);bc(EQ,"string_find_found");ld(10,7,0);ld(11,8,0);cmp(10,11);bc(NE,"string_find_next");addi(7,7,8);addi(8,8,8);subi(9,9,1);branch("string_find_inner");
            label("string_find_next");addi(6,6,1);branch("string_find_outer");label("string_find_found");mov(0,6);emit(0xd65f03c0);

            label("string_split");saveBig();mov(19,0);mov(20,1);ld(21,19,0);ld(22,20,0);zeroCmp(22);bc(EQ,"text_delimiter_trap");imm(23,0);imm(24,1);
            label("string_split_count");mov(0,19);mov(1,20);mov(2,23);call("string_find_from");zeroCmp(0);bc(MI,"string_split_alloc");add(23,0,22);addi(24,24,1);branch("string_split_count");
            label("string_split_alloc");mov(0,24);call("alloc_array");mov(25,0);imm(23,0);imm(26,0);
            label("string_split_parts");mov(0,19);mov(1,20);mov(2,23);call("string_find_from");mov(27,0);zeroCmp(0);bc(GE,"string_split_cut");mov(0,21);
            label("string_split_cut");mov(2,0);mov(0,19);mov(1,23);call("string_slice");imm(3,8);madd(4,26,3,25);st(0,4,8);zeroCmp(27);bc(MI,"string_split_done");add(23,27,22);addi(26,26,1);branch("string_split_parts");
            label("string_split_done");mov(0,25);restoreBig();

            label("string_join");saveBig();mov(19,0);mov(20,1);ld(21,19,0);ld(22,20,0);imm(23,0);imm(24,0);
            label("string_join_length");cmp(24,21);bc(HS,"string_join_alloc");imm(3,8);madd(4,24,3,19);ld(4,4,8);ld(4,4,0);add(23,23,4);zeroCmp(24);bc(EQ,"string_join_check");add(23,23,22);
            label("string_join_check");imm(4,(heapEnd-HEAP_START)/8);cmp(23,4);bc(HI,"memory_trap");addi(24,24,1);branch("string_join_length");
            label("string_join_alloc");mov(0,23);call("alloc_array");mov(25,0);imm(24,0);imm(26,0);
            label("string_join_items");cmp(24,21);bc(HS,"string_join_done");zeroCmp(24);bc(EQ,"string_join_item");imm(6,0);
            label("string_join_sep");cmp(6,22);bc(HS,"string_join_item");imm(3,8);madd(4,6,3,20);ld(5,4,8);madd(4,26,3,25);st(5,4,8);addi(6,6,1);addi(26,26,1);branch("string_join_sep");
            label("string_join_item");imm(3,8);madd(4,24,3,19);ld(27,4,8);ld(7,27,0);imm(6,0);
            label("string_join_copy");cmp(6,7);bc(HS,"string_join_next");imm(3,8);madd(4,6,3,27);ld(5,4,8);madd(4,26,3,25);st(5,4,8);addi(6,6,1);addi(26,26,1);branch("string_join_copy");
            label("string_join_next");addi(24,24,1);branch("string_join_items");label("string_join_done");mov(0,25);restoreBig();

            label("string_replace");push(30);push(19);mov(19,2);call("string_split");mov(1,19);call("string_join");pop(19);pop(30);emit(0xd65f03c0);
            label("text_delimiter_trap");text("Virel trap: empty string delimiter\r\n");branch("halt");

            // Unicode White_Space property, including nonbreaking spaces.
            label("unicode_space");
            for(int[] range:new int[][]{{9,13},{32,32},{0x85,0x85},{0xa0,0xa0},{0x1680,0x1680},{0x2000,0x200a},{0x2028,0x2029},{0x202f,0x202f},{0x205f,0x205f},{0x3000,0x3000}}){
                String next=fresh("space_next");imm(1,range[0]);cmp(0,1);bc(LO,next);imm(1,range[1]);cmp(0,1);bc(LE,"unicode_space_yes");label(next);
            }
            imm(0,0);emit(0xd65f03c0);label("unicode_space_yes");imm(0,1);emit(0xd65f03c0);
            label("string_trim");saveBig();mov(19,0);imm(20,0);ld(21,19,0);
            label("string_trim_start");cmp(20,21);bc(HS,"string_trim_cut");imm(3,8);madd(4,20,3,19);ld(0,4,8);call("unicode_space");zeroCmp(0);bc(EQ,"string_trim_end");addi(20,20,1);branch("string_trim_start");
            label("string_trim_end");cmp(20,21);bc(HS,"string_trim_cut");subi(3,21,1);imm(4,8);madd(5,3,4,19);ld(0,5,8);call("unicode_space");zeroCmp(0);bc(EQ,"string_trim_cut");subi(21,21,1);branch("string_trim_end");
            label("string_trim_cut");mov(0,19);mov(1,20);mov(2,21);call("string_slice");restoreBig();

            if(needsCaseTables){
                label("string_case");saveBig();mov(19,0);mov(23,1);ld(20,19,0);mov(0,20);call("alloc_array");mov(22,0);imm(21,0);
                label("string_case_loop");cmp(21,20);bc(HS,"string_case_done");imm(3,8);madd(4,21,3,19);ld(0,4,8);zeroCmp(23);bc(NE,"string_case_lower");call("unicode_upper");branch("string_case_store");
                label("string_case_lower");call("unicode_lower");label("string_case_store");imm(3,8);madd(4,21,3,22);st(0,4,8);addi(21,21,1);branch("string_case_loop");
                label("string_case_done");mov(0,22);restoreBig();
                for(boolean upper:new boolean[]{true,false}){List<int[]> map=new ArrayList<>();for(int cp=0;cp<=0x10ffff;cp++){int v=upper?Character.toUpperCase(cp):Character.toLowerCase(cp);if(v!=cp)map.add(new int[]{cp,v});}label(upper?"unicode_upper":"unicode_lower");unicodeCaseTree(map,0,map.size());}
            }

            label("utf8_width");imm(1,0x80);cmp(0,1);bc(LO,"utf8_one");imm(1,0x800);cmp(0,1);bc(LO,"utf8_two");imm(1,0x10000);cmp(0,1);bc(LO,"utf8_three");imm(0,4);emit(0xd65f03c0);
            label("utf8_one");imm(0,1);emit(0xd65f03c0);label("utf8_two");imm(0,2);emit(0xd65f03c0);label("utf8_three");imm(0,3);emit(0xd65f03c0);
            label("string_encode");saveBig();mov(19,0);ld(20,19,0);imm(21,0);imm(22,0);
            label("utf8_count");cmp(21,20);bc(HS,"utf8_alloc");imm(3,8);madd(4,21,3,19);ld(0,4,8);call("utf8_width");add(22,22,0);addi(21,21,1);branch("utf8_count");
            label("utf8_alloc");mov(0,22);call("alloc_array");mov(23,0);imm(21,0);imm(24,0);
            label("utf8_encode_loop");cmp(21,20);bc(HS,"utf8_encode_done");imm(3,8);madd(4,21,3,19);ld(25,4,8);mov(0,25);call("utf8_width");mov(27,0);imm(3,1);cmp(27,3);bc(EQ,"utf8_encode_one");imm(3,2);cmp(27,3);bc(EQ,"utf8_encode_two");imm(3,3);cmp(27,3);bc(EQ,"utf8_encode_three");imm(26,262144);imm(6,240);branch("utf8_encode_lead");
            label("utf8_encode_two");imm(26,64);imm(6,192);branch("utf8_encode_lead");label("utf8_encode_three");imm(26,4096);imm(6,224);
            label("utf8_encode_lead");udiv(3,25,26);msub(25,3,26,25);add(3,3,6);utfByteStore(3,23,24);
            label("utf8_encode_cont");imm(4,64);udiv(26,26,4);udiv(3,25,26);msub(25,3,26,25);addi(3,3,128);utfByteStore(3,23,24);imm(4,1);cmp(26,4);bc(NE,"utf8_encode_cont");branch("utf8_encode_next");
            label("utf8_encode_one");utfByteStore(25,23,24);
            label("utf8_encode_next");addi(21,21,1);branch("utf8_encode_loop");label("utf8_encode_done");mov(0,23);restoreBig();

            label("utf8_read_byte");ld(3,0,0);cmp(1,3);bc(HS,"utf8_trap");imm(3,8);madd(4,1,3,0);ld(0,4,8);imm(3,1);andReg(4,0,3);zeroCmp(4);bc(EQ,"utf8_trap");asr1(0,0);imm(3,255);cmp(0,3);bc(HI,"utf8_trap");emit(0xd65f03c0);
            label("string_decode");saveBig();mov(19,0);ld(20,19,0);mov(0,20);call("alloc_array");mov(22,0);imm(21,0);imm(23,0);
            label("utf8_decode_loop");cmp(21,20);bc(HS,"utf8_decode_done");mov(0,19);mov(1,21);call("utf8_read_byte");addi(21,21,1);mov(24,0);imm(3,128);cmp(24,3);bc(LO,"utf8_decode_store");imm(3,0xc2);cmp(24,3);bc(LO,"utf8_trap");imm(3,0xe0);cmp(24,3);bc(LO,"utf8_decode_two");imm(3,0xf0);cmp(24,3);bc(LO,"utf8_decode_three");imm(3,0xf4);cmp(24,3);bc(HI,"utf8_trap");subi(24,24,0xf0);imm(25,3);imm(26,0x10000);branch("utf8_decode_cont");
            label("utf8_decode_two");subi(24,24,0xc0);imm(25,1);imm(26,0x80);branch("utf8_decode_cont");label("utf8_decode_three");subi(24,24,0xe0);imm(25,2);imm(26,0x800);
            label("utf8_decode_cont");mov(0,19);mov(1,21);call("utf8_read_byte");addi(21,21,1);imm(3,128);cmp(0,3);bc(LO,"utf8_trap");imm(3,191);cmp(0,3);bc(HI,"utf8_trap");subi(0,0,128);imm(3,64);madd(24,24,3,0);subi(25,25,1);zeroCmp(25);bc(NE,"utf8_decode_cont");
            cmp(24,26);bc(LO,"utf8_trap");imm(3,0x10ffff);cmp(24,3);bc(HI,"utf8_trap");imm(3,0xd800);cmp(24,3);bc(LO,"utf8_decode_store");imm(3,0xdfff);cmp(24,3);bc(LE,"utf8_trap");
            label("utf8_decode_store");imm(3,8);madd(4,23,3,22);st(24,4,8);addi(23,23,1);branch("utf8_decode_loop");
            label("utf8_decode_done");st(23,22,0);mov(0,22);restoreBig();
            label("utf8_trap");text("Virel trap: invalid UTF-8 byte sequence\r\n");branch("halt");
        }
        void ioRuntime(){
            // PL011 receive FIFO polling, with hardware framing/parity/overrun/break errors rejected.
            label("getc");imm(9,Arm64.UART);
            label("getc_wait");a.load32(10,9,0x18);emit(0x37000000|(4<<19)|((-1&0x3fff)<<5)|10);
            a.load32(0,9,0);imm(3,0xf00);andReg(4,0,3);zeroCmp(4);bc(NE,"uart_rx_trap");imm(3,255);andReg(0,0,3);emit(0xd65f03c0);
            label("uart_rx_trap");text("Virel trap: UART receive error\r\n");branch("halt");
            label("uart_readable");alive(0);imm(9,Arm64.UART);emit(0xd5033fbf);
            a.load32(0,9,24);emit(0xd5033fbf);imm(3,16);andReg(0,0,3);zeroCmp(0);cset(0,EQ);emit(0xd65f03c0);
            label("uart_receive");alive(0);push(30);imm(3,LINE_CR_PENDING);st(31,3,0);emit(0xd5033fbf);call("getc");emit(0xd5033fbf);call("num_encode");pop(30);emit(0xd65f03c0);

            label("io_read");saveBig();imm(3,LINE_CR_PENDING);st(31,3,0);mov(19,0);call("alloc_array");mov(20,0);imm(21,0);
            label("io_read_loop");cmp(21,19);bc(HS,"io_read_done");call("getc");utfByteStore(0,20,21);branch("io_read_loop");
            label("io_read_done");mov(0,20);restoreBig();
            label("io_validate_byte");ld(3,0,0);cmp(1,3);bc(HS,"io_byte_trap");imm(3,8);madd(4,1,3,0);ld(0,4,8);imm(3,1);andReg(4,0,3);zeroCmp(4);bc(EQ,"io_byte_trap");asr1(0,0);imm(3,255);cmp(0,3);bc(HI,"io_byte_trap");emit(0xd65f03c0);
            label("io_byte_trap");text("Virel trap: invalid byte value\r\n");branch("halt");
            label("io_write_bytes");saveBig();mov(19,0);ld(20,19,0);imm(21,0);
            // Validate complete array before producing an external effect.
            label("io_write_validate");cmp(21,20);bc(HS,"io_write_start");mov(0,19);mov(1,21);call("io_validate_byte");addi(21,21,1);branch("io_write_validate");
            label("io_write_start");imm(21,0);label("io_write_loop");cmp(21,20);bc(HS,"io_write_done");mov(0,19);mov(1,21);call("io_validate_byte");call("putc");addi(21,21,1);branch("io_write_loop");
            label("io_write_done");imm(0,0);restoreBig();

            label("io_read_key");saveBig();imm(3,LINE_CR_PENDING);st(31,3,0);call("getc");mov(19,0);imm(20,1);imm(3,128);cmp(19,3);bc(LO,"io_key_alloc");imm(3,194);cmp(19,3);bc(LO,"utf8_trap");imm(20,2);imm(3,224);cmp(19,3);bc(LO,"io_key_alloc");imm(20,3);imm(3,240);cmp(19,3);bc(LO,"io_key_alloc");imm(20,4);imm(3,244);cmp(19,3);bc(HI,"utf8_trap");
            label("io_key_alloc");mov(0,20);call("alloc_array");mov(21,0);imm(22,0);utfByteStore(19,21,22);
            label("io_key_loop");cmp(22,20);bc(HS,"io_key_done");call("getc");utfByteStore(0,21,22);branch("io_key_loop");
            label("io_key_done");mov(0,21);call("string_decode");restoreBig();

            // Grow a private byte buffer as necessary, leaving heap/resource bounds active.
            label("io_read_line");saveBig();imm(21,16);mov(0,21);call("alloc_array");mov(19,0);imm(20,0);imm(23,LINE_CR_PENDING);ld(24,23,0);st(31,23,0);call("getc");mov(22,0);zeroCmp(24);bc(EQ,"io_line_byte");imm(3,10);cmp(22,3);bc(NE,"io_line_byte");
            label("io_line_next");call("getc");mov(22,0);
            label("io_line_byte");imm(3,13);cmp(22,3);bc(EQ,"io_line_cr");imm(3,10);cmp(22,3);bc(EQ,"io_line_done");cmp(20,21);bc(LO,"io_line_store");
            add(21,21,21);mov(0,21);call("alloc_array");mov(25,0);imm(26,0);
            label("io_line_copy");cmp(26,20);bc(HS,"io_line_grown");imm(3,8);madd(4,26,3,19);ld(5,4,8);madd(4,26,3,25);st(5,4,8);addi(26,26,1);branch("io_line_copy");
            label("io_line_grown");mov(19,25);
            label("io_line_store");utfByteStore(22,19,20);branch("io_line_next");
            label("io_line_cr");imm(3,1);st(3,23,0);label("io_line_done");st(20,19,0);mov(0,19);call("string_decode");restoreBig();
        }
        void runtime(){
            label("putc");imm(9,Arm64.UART);a.load32(10,9,0x18);emit(0x37000000|(5<<19)|((-1&0x3fff)<<5)|10);a.store32(0,9,0);emit(0xd65f03c0);
            // Signed decimal formatting, unsigned absolute magnitude; handles Long.MIN_VALUE.
            label("printnum");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"print_big_num");emit(0x9341fc00);label("print_raw");mov(15,30);mov(4,0);String nonneg=fresh("nonnegative"),digit=fresh("digit"),output=fresh("digitout"),next=fresh("nextdigit"),done=fresh("numdone");zeroCmp(4);bc(GE,nonneg);emit(0xcb0403e4);imm(0,'-');call("putc");label(nonneg);imm(5,1_000_000_000_000_000_000L);imm(7,0);imm(8,10);label(digit);emit(0x9ac50886);emit(0x9b0590c4);zeroCmp(6);bc(NE,output);zeroCmp(7);bc(NE,output);imm(0,1);cmp(5,0);bc(NE,next);label(output);addi(0,6,'0');call("putc");imm(7,1);label(next);emit(0x9ac808a5);zeroCmp(5);bc(EQ,done);branch(digit);label(done);mov(30,15);emit(0xd65f03c0);
            arrayRuntime();stringRuntime();objectRuntime();mapRuntime();typedArrayRuntime();typedMapRuntime();numberRuntime();memoryRuntime();hardwareRuntime();coreRuntime();arrayLibraryRuntime();textLibraryRuntime();ioRuntime();if(mmuEnabled)mmuRuntime();
            label("trap");text("Virel trap: integer, division or stack safety violation\r\n");branch("halt");label("halt");emit(0xd503205f);branch("halt");
        }
        void mmuVectors(){
            branch("mmu_boot");
            while((a.code.size()*4)%2048!=0)emit(0xd503201f);
            label("mmu_vectors");for(int i=0;i<16;i++){branch("mmu_fault");for(int j=1;j<32;j++)emit(0xd503201f);}
            label("mmu_boot");
        }
        void tableEntry(long table,int index,long descriptor){imm(9,table);imm(10,descriptor);st(10,9,index*8);}
        void mmuRuntime(){
            // AArch64 EL1, 4 KiB granule, 39-bit lower VA, identity-mapped boot kernel.
            // Only selected RAM and the PL011 page receive valid descriptors.
            label("mmu_enable");
            emit(0xd5384240);imm(3,4);cmp(0,3);bc(NE,"mmu_boot_trap"); // CurrentEL
            emit(0xd5381000);imm(3,1);andReg(4,0,3);zeroCmp(4);bc(NE,"mmu_boot_trap");
            emit(0xd5034fdf); // mask DAIF during bootstrap
            imm(0,Arm64.LOAD+labels.get("mmu_vectors")*4L);emit(0xd518c000); // VBAR_EL1
            emit(0xd5033fdf);
            imm(9,PT_ROOT);imm(10,PT_STACK+4096);
            label("mmu_clear");cmp(9,10);bc(HS,"mmu_tables");st(31,9,0);addi(9,9,8);branch("mmu_clear");
            label("mmu_tables");
            tableEntry(PT_ROOT,0,PT_LOW|3);tableEntry(PT_ROOT,1,PT_RAM|3);
            tableEntry(PT_LOW,(int)(Arm64.UART>>21),PT_UART|3);
            long nx=(1L<<53)|(1L<<54),normal=0x704L,rx=normal|0x80L|(1L<<54)|1,rw=normal|nx|1;
            tableEntry(PT_UART,(int)((Arm64.UART>>12)&511),Arm64.UART|nx|0x403);
            for(int i=0;i<5;i++)tableEntry(PT_RAM,i,0x40000000L+0x200000L*i|rx);
            tableEntry(PT_RAM,7,PT_STACK|3);
            imm(9,PT_STACK+256*8);imm(10,STACK_BOTTOM|rw|2);imm(11,PT_STACK+4096);imm(12,4096);
            label("mmu_stack_pages");cmp(9,11);bc(HS,"mmu_stack_done");st(10,9,0);addi(9,9,8);add(10,10,12);branch("mmu_stack_pages");label("mmu_stack_done");
            for(int i=16;i<25;i++)tableEntry(PT_RAM,i,0x40000000L+0x200000L*i|rw);
            for(int i=32;i<36;i++)tableEntry(PT_RAM,i,0x40000000L+0x200000L*i|rw);
            tableEntry(PT_RAM,40,PT_ROOT|rw);
            imm(0,0xff04);emit(0xd518a200); // MAIR_EL1
            imm(0,(2L<<32)|(2L<<30)|(1L<<23)|(25L<<16)|(3L<<12)|(1L<<10)|(1L<<8)|25L);emit(0xd5182040); // TCR_EL1
            imm(0,PT_ROOT);emit(0xd5182000);imm(0,0);emit(0xd5182020); // TTBR0/1_EL1
            emit(0xd5033f9f);emit(0xd508871f);emit(0xd5033b9f);emit(0xd5033fdf); // DSB, TLBI VMALLE1, DSB, ISB
            emit(0xd5381000);imm(3,(1L<<19)|1);orReg(0,0,3);emit(0xd5181000);emit(0xd5033fdf); // SCTLR_EL1.M + WXN
            emit(0xd65f03c0);
            label("mmu_boot_trap");text("Virel MMU boot trap: expected EL1 with MMU disabled\r\n");branch("halt");
            // Vector entries share a non-returning, stack-independent UART diagnostic.
            label("mmu_fault");emit(0xd5385213);text("Virel MMU fault: EC=");imm(3,1L<<26);udiv(0,19,3);imm(3,63);andReg(0,0,3);call("print_raw");text(" FSC=");imm(3,63);andReg(0,19,3);call("print_raw");text("\r\n");branch("halt");
        }
        void mmuProbe(){
            switch(mmuProbe){
                case ""->{}
                case "guard"->{imm(0,STACK_BOTTOM-8);ld(0,0,0);}
                case "code-write"->{imm(0,Arm64.LOAD);st(31,0,0);}
                case "unmapped"->{imm(0,0x41000000L);ld(0,0,0);}
                case "heap-execute"->{imm(0,HEAP_START);imm(1,0xd65f03c0L);st(1,0,0);emit(0xd63f0000);}
                default->throw new IllegalStateException("unknown MMU probe");
            }
            if(!mmuProbe.isEmpty()){text("Virel MMU probe unexpectedly returned\r\n");branch("halt");}
        }
        byte[] image(Node program){
            for(Node raw:program.children){Node n=raw.tag.equals("visibility")?raw.children.get(0):raw;if(n.tag.equals("const")){if(consts.containsKey(n.value))throw error(n,"duplicate constant");consts.put(n.value,a.evaluate(n.children.get(0)));}else if(n.tag.equals("func")){List<Node> ps=n.children.subList(0,n.children.size()-1);if(ps.size()>8)throw error(n,"up to eight arguments supported");Set<String> names=new HashSet<>();for(Node p:ps)if(!names.add(p.value))throw error(p,"duplicate parameter");String key=n.value+"/"+ps.size();if(functions.putIfAbsent(key,new Function(n,List.copyOf(ps),null,false))!=null)throw error(n,"duplicate function "+key);}}
            registerClasses(program);
            for(Function f:functions.values())shapeCheck(f.node.children.get(f.node.children.size()-1));
            infer(program);
            if(mmuEnabled)mmuVectors();
            imm(16,STACK_TOP-32);mov(31,16);st(31,31,0);st(31,31,8);st(31,31,16);st(31,31,24);imm(28,HEAP_START);imm(0,Arm64.UART);a.writeReg(0x30,0);a.writeReg(0x44,0x7ff);a.writeReg(0x24,13);a.writeReg(0x28,1);a.writeReg(0x2c,0x70);a.writeReg(0x30,0x301);
            if(mmuEnabled){call("mmu_enable");mmuProbe();}
            reset(null);prologue();for(Node raw:program.children){Node n=raw.tag.equals("visibility")?raw.children.get(0):raw;if(!Set.of("func","const","class").contains(n.tag))statement(n);}branch("halt");for(Unit u:units.values())function(u);runtime();resolve();if(a.code.size()*4L>0x800000)throw new IllegalStateException("program overlaps reserved stack");ByteBuffer b=ByteBuffer.allocate(a.code.size()*4).order(ByteOrder.LITTLE_ENDIAN);a.code.forEach(b::putInt);return b.array();
        }
    }
    /** Conservative, flow-insensitive source dependency graph. Diagnostic only. */
    static final class Impact {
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
        String point(String scope,Node n,String kind){String key=scope+"::@"+kind+"#"+(++id)+"@"+n.at.line+":"+n.at.col;node(key);return key;}
        void external(String dst){tick();sources.add(dst);}
        String path(Node n){if(n.tag.equals("name"))return n.value;if(n.tag.equals("member"))return path(n.children.get(0))+"."+n.value;return "?";}
        String root(Node n,String scope){return switch(n.tag){case "name"->var(scope,n.value);case "index"->root(n.children.get(0),scope);default->STATE;};}
        void write(Node l,String scope,String value,String ctrl,boolean compound){
            String dest=root(l,scope);edge(value,dest);edge(ctrl,dest);
            if(l.tag.equals("index")||l.tag.equals("member")||l.tag.equals("supermember")){edge(expr(l,scope,ctrl),dest);if(!l.tag.equals("index")){edge(dest,STATE);edge(dest,effects(scope));}}
            if(compound)edge(dest,value);
        }
        String expr(Node n,String scope,String ctrl){
            tick();if(n.tag.equals("name")){String v=var(scope,n.value);node(v);return v;}
            String detail=n.tag.equals("call")?":"+path(n.children.get(0)):Set.of("methodcall","supermethod","new").contains(n.tag)?":"+n.value:"";
            String out=point(scope,n,n.tag+detail);
            switch(n.tag){
                case "number","string","boolean","null","funcref"->{}
                case "call"->{
                    String name=path(n.children.get(0));List<String> args=new ArrayList<>();
                    for(int i=1;i<n.children.size();i++)args.add(expr(n.children.get(i),scope,ctrl));
                    Proc p=procs.get(name+"/"+args.size());
                    if(p!=null){edge(ctrl,control(p.key));for(int i=0;i<args.size();i++)edge(args.get(i),var(p.key,p.params.get(i).value));edge(ret(p.key),out);String e=point(scope,n,"invoke-effects");edge(effects(p.key),e);edge(ctrl,e);edge(e,effects(scope));}
                    else if(name.equals("io.print")||name.equals("io.println")||name.equals("io.write")||name.equals("hardware.halt")||name.equals("assert")){
                        String sink=point(scope,n,"effect:"+name);for(String a:args)edge(a,sink);edge(ctrl,sink);edge(sink,out);edge(sink,effects(scope));
                    }else if(PURE.contains(name)||RuntimeArm64.CORE_BUILTINS.containsKey(name)||(RuntimeArm64.ARRAY_BUILTINS.containsKey(name)&&!Set.of("array.map","array.filter").contains(name))||RuntimeArm64.TEXT_BUILTINS.containsKey(name)){for(String a:args)edge(a,out);if(name.equals("Memory.sizeOf"))edge(STATE,out);}
                    else {for(String a:args)edge(a,out);edge(ctrl,out);external(out);edge(out,effects(scope));if(!name.equals("device.get")&&!name.equals("hardware.register"))edge(out,STATE);}
                }
                case "methodcall","supercall","supermethod","new"->{
                    // Dispatch and constructor effects are conservatively unknown.
                    for(Node c:n.children)edge(expr(c,scope,ctrl),out);
                    edge(ctrl,out);edge(STATE,out);external(out);edge(out,STATE);edge(out,effects(scope));
                }
                case "member","supermember"->{for(Node c:n.children)edge(expr(c,scope,ctrl),out);edge(STATE,out);}
                case "unary","postfix"->{String a=expr(n.children.get(0),scope,ctrl);edge(a,out);if(n.value.equals("++")||n.value.equals("--"))write(n.children.get(0),scope,out,ctrl,true);}
                case "binary"->{
                    String l=expr(n.children.get(0),scope,ctrl);edge(l,out);
                    String rightCtrl=ctrl;if(n.value.equals("and")||n.value.equals("or")){rightCtrl=point(scope,n,"short-control");edge(ctrl,rightCtrl);edge(l,rightCtrl);}
                    edge(expr(n.children.get(1),scope,rightCtrl),out);
                }
                default->{for(Node c:n.children)edge(expr(c,scope,ctrl),out);if(!Set.of("array","map","entry","index").contains(n.tag)){external(out);edge(out,STATE);}}
            }
            return out;
        }
        void stmt(Node n,String scope,String ctrl){
            tick();
            switch(n.tag){
                case "program","block"->{for(Node c:n.children)stmt(c,scope,ctrl);}
                case "expression"->expr(n.children.get(0),scope,ctrl);
                case "assign"->{String v=expr(n.children.get(1),scope,ctrl);write(n.children.get(0),scope,v,ctrl,!n.value.equals("="));}
                case "return"->{edge(ctrl,ret(scope));if(!n.children.isEmpty())edge(expr(n.children.get(0),scope,ctrl),ret(scope));}
                case "if","while"->{String c=point(scope,n,"branch-control");edge(ctrl,c);edge(expr(n.children.get(0),scope,ctrl),c);for(int i=1;i<n.children.size();i++)stmt(n.children.get(i),scope,c);}
                case "for"->{stmt(n.children.get(0),scope,ctrl);String c=point(scope,n,"loop-control");edge(ctrl,c);edge(expr(n.children.get(1),scope,ctrl),c);stmt(n.children.get(3),scope,c);stmt(n.children.get(2),scope,c);}
                case "foreach"->{String c=point(scope,n,"loop-control"),seq=expr(n.children.get(0),scope,ctrl);edge(ctrl,c);edge(seq,c);edge(seq,var(scope,n.value));edge(c,var(scope,n.value));stmt(n.children.get(1),scope,c);}
                case "func","class","const","empty","break","continue"->{}
                default->{String x=point(scope,n,"unknown-statement");external(x);edge(x,STATE);edge(x,ret(scope));}
            }
        }
        String run(Node linked){
            try{
                node(STATE);
                for(Node n:linked.children){tick();if(n.tag.equals("func")){List<Node> ps=n.children.subList(0,n.children.size()-1);String key=n.value+"/"+ps.size();procs.put(key,new Proc(key,ps,n.children.get(n.children.size()-1)));}}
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
    /** Resolves local modules before machine code generation; no runtime loader or network. */
    static final class Modules {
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
        Modules(Path entry)throws IOException{root=entry.toAbsolutePath().normalize().getParent().toRealPath();}
        static String qualify(String scope,String name){return scope.isEmpty()?name:scope+"."+name;}
        static String path(Node n){if(n.tag.equals("name"))return n.value;if(n.tag.equals("member")){String p=path(n.children.get(0));return p==null?null:p+"."+n.value;}return null;}
        static Node node(Node n,String value,List<Node> c){return new Node(n.tag,value,n.at,c);}
        static Node name(Node n,String v){return new Node("name",v,n.at,List.of());}
        Diagnostic fail(Node n,String msg){return new Diagnostic(n.at,msg);}
        Module load(Path p,Node from)throws IOException{
            Path real;
            try{real=p.toRealPath();}catch(IOException e){if(from!=null)throw fail(from,"cannot read module: "+from.value);throw e;}
            if(!real.startsWith(root)||!Files.isRegularFile(real)){if(from!=null)throw fail(from,"module must be a file inside the entry directory");throw new IOException("entry outside project root");}
            if(visiting.contains(real))throw fail(from,"circular module dependency: "+root.relativize(real));
            Module old=loaded.get(real);if(old!=null)return old;
            List<Tok> tokens=new Lexer(Files.readString(real,StandardCharsets.UTF_8)).run().stream().map(t->new Tok(t.kind,t.text,t.line,t.col,root.relativize(real).toString())).toList();
            Module m=new Module(real,loaded.size(),new Parser(tokens).program());loaded.put(real,m);visiting.add(real);
            for(Node n:m.ast.children){
                if(n.tag.equals("import")||n.tag.equals("include")){
                    Path rel;
                    try{rel=Path.of(n.value);}catch(InvalidPathException e){throw fail(n,"invalid module path");}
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
            for(Node n:m.ast.children)collect(m,n,"",true);
            for(Node n:m.ast.children)if(!Set.of("func","const","visibility","namespace","import","include").contains(n.tag))variables(n,m.globals);
            visiting.remove(real);return m;
        }
        void collect(Module m,Node raw,String scope,boolean inherited){
            Node n=raw;boolean exported=inherited;
            if(n.tag.equals("visibility")){exported=inherited&&n.value.equals("public");n=n.children.get(0);if(!Set.of("func","const","namespace","class").contains(n.tag))throw fail(n,"visibility applies only to declarations");}
            if(n.tag.equals("namespace")){
                String inner=qualify(scope,n.value);
                for(Node x:n.children.get(0).children)collect(m,x,inner,exported);
            }else if(n.tag.equals("func")||n.tag.equals("const")||n.tag.equals("class")){
                String q=qualify(scope,n.value), key=q+(n.tag.equals("func")?"/"+(n.children.size()-1):"");
                if(Set.of("io.print","io.println","hardware.halt","array.fill","function").contains(q)||RuntimeArm64.STRING_BUILTINS.containsKey(q)||RuntimeArm64.MAP_BUILTINS.containsKey(q)||(RuntimeArm64.CORE_BUILTINS.containsKey(q)&&!q.startsWith("math."))||RuntimeArm64.IO_BUILTINS.containsKey(q)||RuntimeArm64.TEXT_BUILTINS.containsKey(q)||RuntimeArm64.ARRAY_BUILTINS.containsKey(q)||RuntimeArm64.CAP_BUILTINS.contains(q))throw fail(n,"reserved built-in name: "+q);
                Symbol sym=new Symbol(key,m.prefix+q,scope,exported,n);
                if(m.own.putIfAbsent(key,sym)!=null||m.imported.containsKey(key))throw fail(n,"duplicate or imported definition: "+key);
                definitions.add(new Definition(sym,m));
            }else if(!scope.isEmpty())throw fail(n,"namespace currently permits declarations only");
        }
        void variables(Node n,Set<String> out){
            if(Set.of("func","class","namespace","const").contains(n.tag))return;
            if(n.tag.equals("assign")&&n.children.get(0).tag.equals("name"))out.add(n.children.get(0).value);
            if(n.tag.equals("foreach"))out.add(n.value);
            for(Node c:n.children)variables(c,out);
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
                if(s.isEmpty())return null;int dot=s.lastIndexOf('.');s=dot<0?"":s.substring(0,dot);
            }
        }
        boolean dynamicReceiver(Node n,Set<String> locals){
            while(n.tag.equals("member"))n=n.children.get(0);
            return !n.tag.equals("name")||locals.contains(n.value)||n.value.equals("this");
        }
        Node namedFunctionReference(Module m,Node n,String scope,String path,Integer arity){
            if(path==null)return null;Symbol chosen=null;int actual=-1;
            for(int i=0;i<=8;i++){if(arity!=null&&i!=arity)continue;Symbol x=lookup(m,scope,path+"/"+i,n);if(x!=null&&x.node.tag.equals("func")){if(chosen!=null)throw fail(n,"ambiguous function reference: "+path+"; use function(name, arity)");chosen=x;actual=i;}}
            return chosen==null?null:new Node("funcref",chosen.internal+"/"+actual,n.at,List.of());
        }
        Node rewrite(Module m,Node n,String scope,Set<String> locals,boolean top){
            if(Set.of("import","include","namespace","func","const","visibility","class").contains(n.tag))throw fail(n,"declaration or module directive must be at module/namespace level");
            if(n.tag.equals("new")){
                Symbol x=lookup(m,scope,n.value,n);if(x==null||!x.node.tag.equals("class"))throw fail(n,"unknown class: "+n.value);
                return node(n,x.internal,n.children.stream().map(c->rewrite(m,c,scope,locals,top)).toList());
            }
            if(n.tag.equals("call")){
                Node target=n.children.get(0);
                if(target.tag.equals("name")&&target.value.equals("function")&&!locals.contains("function")){
                    if(n.children.size()!=3||!n.children.get(2).tag.equals("number"))throw fail(n,"function(name, arity) requires a literal arity");
                    int arity;try{arity=Integer.parseInt(n.children.get(2).value);}catch(NumberFormatException e){throw fail(n,"invalid function arity");}
                    if(arity<0||arity>8)throw fail(n,"function arity must be 0..8");
                    Node ref=namedFunctionReference(m,n,scope,path(n.children.get(1)),arity);if(ref==null)throw fail(n,"unknown function reference");return ref;
                }
                if((target.tag.equals("name")&&locals.contains(target.value))||(!target.tag.equals("name")&&!target.tag.equals("member"))){
                    return new Node("valuecall","",n.at,n.children.stream().map(c->rewrite(m,c,scope,locals,top)).toList());
                }
                boolean superCtor=target.tag.equals("name")&&target.value.equals("super");
                boolean superMethod=target.tag.equals("member")&&target.children.get(0).tag.equals("name")&&target.children.get(0).value.equals("super");
                if(superCtor||superMethod){
                    List<Node> c=new ArrayList<>();c.add(name(target,"this"));
                    for(int i=1;i<n.children.size();i++)c.add(rewrite(m,n.children.get(i),scope,locals,top));
                    return new Node(superCtor?"supercall":"supermethod",superCtor?"":target.value,n.at,c);
                }
                if(target.tag.equals("member")&&dynamicReceiver(target.children.get(0),locals)){
                    List<Node> c=new ArrayList<>();c.add(rewrite(m,target.children.get(0),scope,locals,top));
                    for(int i=1;i<n.children.size();i++)c.add(rewrite(m,n.children.get(i),scope,locals,top));
                    return new Node("methodcall",target.value,n.at,c);
                }
                String p=path(target);Symbol x=p==null?null:lookup(m,scope,p+"/"+(n.children.size()-1),n);
                List<Node> c=new ArrayList<>();c.add(x==null?target:name(target,x.internal));
                for(int i=1;i<n.children.size();i++)c.add(rewrite(m,n.children.get(i),scope,locals,top));
                return node(n,n.value,c);
            }
            if(n.tag.equals("name")||n.tag.equals("member")){
                if(n.tag.equals("member")&&n.children.get(0).tag.equals("name")&&n.children.get(0).value.equals("super"))return new Node("supermember",n.value,n.at,List.of(name(n,"this")));
                if(n.tag.equals("member")&&dynamicReceiver(n.children.get(0),locals))return node(n,n.value,List.of(rewrite(m,n.children.get(0),scope,locals,top)));
                String p=path(n);
                if(n.tag.equals("name")&&locals.contains(p))return top?name(n,m.prefix+p):n;
                Symbol x=p==null?null:lookup(m,scope,p,n);
                if(x!=null)return name(n,x.internal);
                Node ref=namedFunctionReference(m,n,scope,p,null);if(ref!=null)return ref;
                if(top&&n.tag.equals("name"))return name(n,m.prefix+p);
            }
            if(n.tag.equals("foreach")&&!locals.contains(n.value)&&lookup(m,scope,n.value,n)!=null)throw fail(n,"foreach binding collides with constant");
            return node(n,top&&n.tag.equals("foreach")?m.prefix+n.value:n.value,n.children.stream().map(c->rewrite(m,c,scope,locals,top)).toList());
        }
        Node functionDefinition(Module m,Node n,String scope,String name,boolean method){
            List<Node> c=new ArrayList<>(n.children.subList(0,n.children.size()-1));
            Set<String> locals=new LinkedHashSet<>();for(Node p:c)locals.add(p.value);
            if(method)locals.add("this");
            Node body=n.children.get(n.children.size()-1);Set<String> assigned=new LinkedHashSet<>();variables(body,assigned);
            for(String v:assigned){if(!locals.contains(v)&&lookup(m,scope,v,n)!=null)throw fail(n,"variable collides with constant: "+v);locals.add(v);}
            c.add(rewrite(m,body,scope,locals,false));return node(n,name,c);
        }
        Node definition(Definition d){
            Symbol x=d.symbol;Module m=d.module;Node n=x.node;
            if(n.tag.equals("const"))return node(n,x.internal,List.of(rewrite(m,n.children.get(0),x.scope,Set.of(),false)));
            if(n.tag.equals("class")){
                List<Node> parts=new ArrayList<>();
                if(n.children.size()==2){Node base=n.children.get(0);Symbol b=lookup(m,x.scope,base.value,base);if(b==null||!b.node.tag.equals("class"))throw fail(base,"unknown base class: "+base.value);parts.add(node(base,b.internal,List.of()));}
                Node b=n.children.get(n.children.size()-1);List<Node> members=new ArrayList<>();
                for(Node raw:b.children){
                    Node member=raw.tag.equals("visibility")?raw.children.get(0):raw;
                    Node changed;
                    if(member.tag.equals("func"))changed=functionDefinition(m,member,x.scope,member.value,true);
                    else if(member.tag.equals("assign")&&member.value.equals("=")&&member.children.get(0).tag.equals("name"))
                        changed=node(member,member.value,List.of(member.children.get(0),rewrite(m,member.children.get(1),x.scope,Set.of(),false)));
                    else throw fail(member,"class members must be initialized fields or methods");
                    members.add(raw.tag.equals("visibility")?node(raw,raw.value,List.of(changed)):changed);
                }
                parts.add(node(b,b.value,members));return node(n,x.internal,parts);
            }
            return functionDefinition(m,n,x.scope,x.internal,false);
        }
        void initialize(Module m,List<Node> out,Set<Module> initialized){
            if(!initialized.add(m))return;
            for(String v:m.globals)if(lookup(m,"",v,m.ast)!=null)throw fail(m.ast,"variable collides with constant: "+v);
            // Include executes once per linked module, dependency in source order.
            for(Node n:m.ast.children){
                if(n.tag.equals("include"))initialize(m.dependencies.get(n),out,initialized);
                else if(!Set.of("import","namespace","func","const","class","visibility").contains(n.tag)){
                    out.add(rewrite(m,n,"",m.globals,true));
                }
            }
        }
        Node link(Path entry)throws IOException{
            Module m=load(entry.toAbsolutePath().normalize(),null);List<Node> all=new ArrayList<>();
            for(Definition d:definitions)all.add(definition(d));
            initialize(m,all,new HashSet<>());return node(m.ast,"",all);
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
    static void usage(){System.err.println("Usage: virelc --tokens | --ast | --parse <file.vir>; virelc --target arm64-virt[-runtime] <file.vir> -o <kernel.elf> [--heap-bytes N] [--allow-hardware uart0,counter] [--opt-level 0..3] [--opt-budget N] [--impact-report path] [--impact-budget N] [--mmu on|off] [--mmu-probe guard|code-write|unmapped|heap-execute]; virelc --self-test");}
    public static void main(String[] args)throws Exception{
        try {if(args.length==1&&args[0].equals("--self-test")){selfTest();return;}if((args.length>=5&&args.length%2==1)&&args[0].equals("--target")&&(args[1].equals("arm64-virt")||args[1].equals("arm64-virt-runtime"))&&args[3].equals("-o")){Path entry=Path.of(args[2]);long heap=RuntimeArm64.HEAP_END-RuntimeArm64.HEAP_START;Set<String> hardware=new HashSet<>(),seen=new HashSet<>();int optLevel=2;long optBudget=100000,impactBudget=100000;Path impactReport=null;boolean mmu=false;String mmuProbe="";for(int i=5;i<args.length;i+=2){if(!args[1].equals("arm64-virt-runtime")||!seen.add(args[i]))throw new Diagnostic(1,1,"invalid runtime option");switch(args[i]){case "--heap-bytes"->{try{heap=Long.parseLong(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid heap budget");}if(heap<1024||heap>RuntimeArm64.HEAP_END-RuntimeArm64.HEAP_START||heap%8!=0)throw new Diagnostic(1,1,"heap budget must be 1024..16777216 bytes, divisible by 8");}case "--opt-level"->{try{optLevel=Integer.parseInt(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid optimization level");}if(optLevel<0||optLevel>3)throw new Diagnostic(1,1,"optimization level must be 0..3");}case "--opt-budget"->{try{optBudget=Long.parseLong(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid optimization budget");}if(optBudget<0||optBudget>1000000)throw new Diagnostic(1,1,"optimization budget must be 0..1000000");}case "--impact-report"->impactReport=Path.of(args[i+1]);case "--impact-budget"->{try{impactBudget=Long.parseLong(args[i+1]);}catch(NumberFormatException e){throw new Diagnostic(1,1,"invalid impact budget");}if(impactBudget<0||impactBudget>1000000)throw new Diagnostic(1,1,"impact budget must be 0..1000000");}case "--mmu"->{if(!Set.of("on","off").contains(args[i+1]))throw new Diagnostic(1,1,"MMU option must be on or off");mmu=args[i+1].equals("on");}case "--mmu-probe"->{if(!Set.of("guard","code-write","unmapped","heap-execute").contains(args[i+1]))throw new Diagnostic(1,1,"unknown MMU probe");mmuProbe=args[i+1];}case "--allow-hardware"->{for(String cap:args[i+1].split(",",-1)){if(!Set.of("uart0","counter").contains(cap)||!hardware.add(cap))throw new Diagnostic(1,1,"unknown or duplicate hardware permission "+cap);}}default->throw new Diagnostic(1,1,"unknown runtime option "+args[i]);}}RuntimeArm64 compiler=args[1].equals("arm64-virt-runtime")?new RuntimeArm64(heap,hardware,optLevel,optBudget):null;if(!mmu&& !mmuProbe.isEmpty())throw new Diagnostic(1,1,"MMU probes require --mmu on");if(compiler!=null){compiler.mmuEnabled=mmu;compiler.mmuProbe=mmuProbe;}Node linked=compiler!=null?new Modules(entry).link(entry):parse(Files.readString(entry,StandardCharsets.UTF_8));byte[] output=Arm64.elf(compiler!=null?compiler.image(linked):new Arm64().image(linked));if(impactReport!=null){if(impactReport.toAbsolutePath().normalize().equals(Path.of(args[4]).toAbsolutePath().normalize())||impactReport.toAbsolutePath().normalize().equals(entry.toAbsolutePath().normalize()))throw new Diagnostic(1,1,"impact report must have its own output path");Files.writeString(impactReport,new Impact(impactBudget).run(linked),StandardCharsets.UTF_8);}Files.write(Path.of(args[4]),output);System.out.println("AArch64 ELF: "+args[4]+" ("+output.length+" bytes)");if(compiler!=null)System.out.println("Optimization O"+optLevel+": rules="+compiler.ruleHits+", folds="+compiler.foldHits+", DAG reuse="+compiler.dagHits+", budget remaining="+compiler.optBudget);return;}if(args.length!=2){usage();System.exit(2);}String s=Files.readString(Path.of(args[1]),StandardCharsets.UTF_8);switch(args[0]){case "--tokens"->new Lexer(s).run().forEach(System.out::println);case "--ast"->System.out.print(parse(s).dump());case "--parse"->{parse(s);System.out.println("Syntax OK: "+args[1]);}default->{usage();System.exit(2);}}}catch(Diagnostic e){System.err.println((e.located?"":args.length>2&&args[0].equals("--target")?args[2]+":":args.length>1?args[1]+":":"")+e.getMessage());System.exit(1);}
    }
}
