import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Freestanding, checked native runtime backend. */
final class RuntimeArm64 {


    final long heapEnd,bitmapEnd;
    final Set<String> hardware;
    NativeObject nativeObject;
    boolean timer(){return hardware.contains("timer");}
    void nativeArity(String name,int count,Node n){
        var entry=nativeObject==null?null:nativeObject.exports.get(name);
        if(entry==null||entry.arity()!=count)throw error(n,"missing native binding or wrong arity: "+name);
    }
    boolean neon;
    boolean mmuEnabled=false;
    String mmuProbe="";
    static final long PT_ROOT=VirtBoard.TABLES, PT_LOW=PT_ROOT+4096,PT_RAM=PT_ROOT+8192,PT_UART=PT_ROOT+12288,PT_STACK=PT_ROOT+16384;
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
        if(!n.tag().equals("number")||n.value().length()>24)return null;
        // Avoid even attempting expensive exponent/decimal parsing in optional analysis.
        String v=n.value();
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
        else if(n.tag().equals("binary")&&Set.of("+","-","*").contains(n.value())){
            Fold l=fold(n.children().get(0),depth+1),r=fold(n.children().get(1),depth+1);
            if(l!=null&&r!=null)try{
                long v=switch(n.value()){case "+"->Math.addExact(l.value,r.value);case "-"->Math.subtractExact(l.value,r.value);default->Math.multiplyExact(l.value,r.value);};
                if(v>=-(1L<<62)&&v<(1L<<62))result=intern(new FoldKey(n.value(),0,l.id,r.id),v);
            }catch(ArithmeticException ignored){}
        }
        folds.put(n,Optional.ofNullable(result));return result;
    }
    final long STACK_TOP,STACK_BOTTOM,HEAP_START,HEAP_END,BITMAP_START,MARK_START,MARK_END,LINE_CR_PENDING,HANDLER;
    final boolean user,worker;
    UserContext tasks;
    RuntimeArm64(){this(16777216);}
    RuntimeArm64(long bytes){this(bytes,Set.of());}
    RuntimeArm64(long bytes,Set<String> hardware){this(bytes,hardware,2,100000);}
    RuntimeArm64(long bytes,Set<String> hardware,int optLevel,long optBudget){
        this(bytes,hardware,optLevel,optBudget,false);
    }
    RuntimeArm64(long bytes,Set<String> hardware,int optLevel,long optBudget,boolean user){
        this(bytes,hardware,optLevel,optBudget,user,false);
    }
    RuntimeArm64(long bytes,Set<String> hardware,int optLevel,long optBudget,boolean user,boolean worker){
        this.user=user;this.worker=worker;
        STACK_TOP=worker?0x43400000L:user?0x80600000L:0x41000000L;STACK_BOTTOM=STACK_TOP-0x100000;
        HANDLER=STACK_TOP-48;LINE_CR_PENDING=STACK_TOP-8;
        HEAP_START=worker?STACK_TOP:user?STACK_TOP:0x42000000L;HEAP_END=worker?0x43600000L:user?0x80800000L:0x43000000L;
        BITMAP_START=HEAP_END;MARK_START=worker?0x43800000L:user?0x80a00000L:0x44000000L;MARK_END=MARK_START+0x800000;
        this.hardware=Set.copyOf(hardware);this.optLevel=optLevel;this.optBudget=optBudget;
        if(bytes<1024||bytes>HEAP_END-HEAP_START||bytes%8!=0)throw new IllegalArgumentException("heap budget must be 1024..16777216 bytes, divisible by 8");
        heapEnd=HEAP_START+bytes;bitmapEnd=BITMAP_START+((bytes+511)/512)*8;
    }
    static final int FRAME=1024, EQ=0, NE=1, HS=2, LO=3, MI=4, VS=6, HI=8, GE=10, LT=11, GT=12, LE=13;
    static final class Ty {
        static final Ty NULL=new Ty("null",null),INT=new Ty("INT",null),BOOL=new Ty("BOOL",null),ARRAY=new Ty("ARRAY",null,INT),STRING=new Ty("STRING",null),MEMORY=new Ty("MemoryRegion",null),UART=new Ty("UART",null),REGISTER=new Ty("HardwareRegister",null),VOID=new Ty("VOID",null),UNKNOWN=new Ty("UNKNOWN",null);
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
    final IdentityHashMap<Node,Ty> alternatives=new IdentityHashMap<>();
    void collectReferences(Node n,Map<String,List<Node>> refs){
        if(n.tag().equals("class")||n.tag().equals("func"))return;
        if(n.tag().equals("assign")&&n.value().equals("=")&&n.children().getFirst().tag().equals("name")
                &&n.children().get(1).tag().equals("funcref"))
            refs.computeIfAbsent(n.children().getFirst().value(),k->new ArrayList<>()).add(n.children().get(1));
        for(Node c:n.children())collectReferences(c,refs);
    }
    void planReferences(Node body){
        Map<String,List<Node>> refs=new LinkedHashMap<>();
        collectReferences(body,refs);
        for(List<Node> choices:refs.values()){
            if(choices.size()<2)continue;
            Ty type=functionType(choices.getFirst().value(),choices.getFirst());
            for(Node n:choices)type=union(type,functionType(n.value(),n),n);
            for(Node n:choices)alternatives.put(n,type);
        }
    }
    Ty referenceType(Node n){return alternatives.getOrDefault(n,functionType(n.value(),n));}
    Ty functionValue(Node n){Ty t=referenceType(n);numberLiteral(functionIds.computeIfAbsent(n.value(),k->functionIds.size()+1));return t;}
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
        if(first.functionKey!=null&&next.functionKey!=null)return union(first,next,n);
        if(first==Ty.NULL && next.klass!=null)return next;require(next,first,n);return first;
    }
    String equalLabel(Ty t){if(t.mapValue!=null)return mapEqLabels.computeIfAbsent(t,k->fresh("map_eq"));return t.element==null||t.element==Ty.BOOL||t.element.functionKey!=null||capability(t.element)||t.element.klass!=null?"array_equal":arrayEqLabels.computeIfAbsent(t,k->fresh("typed_eq"));}
    String arrayPrintLabel(Ty t){if(t.mapValue!=null)return mapPrintLabels.computeIfAbsent(t,k->fresh("map_print"));return t==Ty.ARRAY?"print_object_array":arrayPrintLabels.computeIfAbsent(t,k->fresh("typed_print"));}
    record Field(String name,Node initial,Ty type,int offset,boolean exported,Klass owner){}
    record Method(String name,String key,Function function,boolean exported){}
    static final class Klass {
        final String key,name,printLabel,printBody;final Ty type;final Node node;final int id;Klass base;
        final Map<String,Field> fields=new LinkedHashMap<>();
        final Map<String,Method> methods=new LinkedHashMap<>();
        Klass(Node n,String label,int id){node=n;key=n.value();name=key.substring(key.lastIndexOf('$')+1);printLabel=label;printBody=label+"_body";this.id=id;type=new Ty("OBJECT("+name+")",this);}
    }
    final Map<String,Klass> classes=new LinkedHashMap<>();Klass currentClass;
    static final Map<String,Integer> STRING_BUILTINS=Map.of("string",1,"string.length",1,"string.codePointAt",2,"string.fromCodePoint",1,"string.slice",3,"string.indexOf",2,"string.contains",2);
    static final Map<String,Integer> MAP_BUILTINS=Map.of("map.get",2,"map.put",3,"map.remove",2,"map.contains",2,"map.keys",1,"map.values",1,"map.merge",2,"map.empty",1);
    static final Map<String,Integer> IO_BUILTINS=Map.of("io.readKey",0,"io.readLine",0,"io.read",1,"io.write",1);

    static final Map<String,Integer> TEXT_BUILTINS=Map.of("string.split",2,"string.join",2,"string.replace",3,"string.trim",1,"string.upper",1,"string.lower",1,"string.encode",1,"string.decode",1);
    boolean needsCaseTables;
    static final Map<String,Integer> ARRAY_BUILTINS=Map.ofEntries(Map.entry("array.append",2),Map.entry("array.insert",3),Map.entry("array.remove",2),Map.entry("array.slice",3),Map.entry("array.concat",2),Map.entry("array.reverse",1),Map.entry("array.contains",2),Map.entry("array.indexOf",2),Map.entry("array.sort",1),Map.entry("array.map",2),Map.entry("array.filter",2));
    record CallbackKey(Ty fn,Ty element,boolean filter){}
    final Map<CallbackKey,String> callbackLabels=new LinkedHashMap<>();
    boolean callbackBuiltin(String name){return name.equals("array.map")||name.equals("array.filter");}
    Ty callbackResult(String name,Ty source,Ty result,Node n){if(result==Ty.UNKNOWN)return Ty.UNKNOWN;if(name.equals("array.filter")){require(result,Ty.BOOL,n);return source;}requireValue(result,n);return arrayOf(result,n);}
    final Map<Ty,String> arrayFindLabels=new LinkedHashMap<>();
    static final Map<String,Integer> CORE_BUILTINS=Map.ofEntries(
        Map.entry("number",1),Map.entry("boolean",1),Map.entry("type",1),Map.entry("is",2),Map.entry("assert",1),
        Map.entry("math.abs",1),Map.entry("math.min",2),Map.entry("math.max",2),Map.entry("math.floor",1),Map.entry("math.ceil",1),Map.entry("math.round",1),Map.entry("math.pow",2),Map.entry("math.gcd",2),Map.entry("math.lcm",2),Map.entry("math.sum",1),Map.entry("math.sqrt",1));
    static final Set<String> CAP_BUILTINS=Set.of("Memory.allocate","Memory.sizeOf","Memory.pageSize","device.get","hardware.register","Timer.wait","Timer.waitDevice","Timer.arm","Timer.interrupts","CPU.level","CPU.id","CPU.start","IRQ.wait","IRQ.signal","Pages.allocate","Pages.free","Pages.map","Pages.unmap","CPU.create","CPU.resume","CPU.release","CPU.resumeA","CPU.resumeB","CPU.yield","CPU.value","CPU.mapA","CPU.mapB","CPU.unmapA","CPU.unmapB","Shared.load","Shared.store","Shared.fetchAdd","Shared.fence");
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
    record Loop(String exit,String next,int depth){}
    int handlerDepth;

    void leaveHandlers(int depth){
        for(int i=depth;i<handlerDepth;i++){
            imm(9,HANDLER);ld(10,31,0);st(10,9,0);addi(31,31,96);
        }
    }
    void emitTry(Node n){
        String body=fresh("protected"),done=fresh("handled");
        Set<String> before=new LinkedHashSet<>(assigned);
        call("install_handler");
        branch(body);
        // The unwinder resumes here with the thrown string in x0.
        bind(n.value(),Ty.STRING,n);
        statement(n.children().get(1));
        Set<String> caught=assigned;
        branch(done);
        label(body);
        assigned=before;
        handlerDepth++;
        statement(n.children().get(0));
        leaveHandlers(handlerDepth-1);
        handlerDepth--;
        assigned.retainAll(caught);
        label(done);
    }
    void exceptionRuntime(){
        // [previous handler, catch PC, frame pointer, x19..x27]. x28 is the live heap cursor.
        label("install_handler");
        subi(31,31,96);checkStack();
        imm(9,HANDLER);ld(10,9,0);st(10,31,0);
        addi(10,30,4);st(10,31,8);st(29,31,16);
        for(int r=19;r<=27;r++)st(r,31,24+(r-19)*8);
        mov(10,31);st(10,9,0);emit(0xd65f03c0);
        label("raise_string");imm(9,HANDLER);ld(10,9,0);zeroCmp(10);bc(EQ,"uncaught");
        mov(31,10);ld(11,31,0);st(11,9,0);ld(30,31,8);ld(29,31,16);
        for(int r=19;r<=27;r++)ld(r,31,24+(r-19)*8);
        addi(31,31,96);emit(0xd65f03c0);
        label("uncaught");push(0);text("Virel uncaught: ");pop(0);call("printstring");text("\r\n");branch("halt");
    }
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
    void checkStack(){imm(16,STACK_BOTTOM+(timer()?2048:0));mov(17,31);cmp(17,16);bc(LO,"trap");}
    void push(int r){subi(31,31,16);checkStack();st(r,31,0);} void pop(int r){ld(r,31,0);addi(31,31,16);}
    int framePatch,frameBytes;
    final Map<String,Integer> uniqueSlots=new HashMap<>();
    final Map<Integer,Integer> incoming=new HashMap<>();
    void prologue(){
        frameBytes=0;incoming.clear();uniqueSlots.clear();
        subi(31,31,16);checkStack();st(29,31,0);st(30,31,8);
        framePatch=a.code.size();subi(31,31,0);checkStack();mov(29,31);
    }
    int finishFrame(){
        int size=(frameBytes+15)&~15;
        a.code.set(framePatch,a.code.get(framePatch)|(size<<10));
        incoming.forEach((pos,arg)->a.code.set(pos,a.code.get(pos)|((size/8+2+arg)<<10)));
        return size;
    }
    void epilogue(){mov(31,29);addi(31,31,finishFrame());ld(29,31,0);ld(30,31,8);addi(31,31,16);emit(0xd65f03c0);}
    Diagnostic error(Node n,String msg){return new Diagnostic(n.at(),msg);}
    boolean subtype(Klass child,Klass parent){for(Klass k=child;k!=null;k=k.base)if(k==parent)return true;return false;}
    boolean assignable(Ty got,Ty expected){return got==expected||(got.functionKey!=null&&expected.functionKey!=null&&!captures.containsKey(got)&&!captures.containsKey(expected)&&targets(expected).containsAll(targets(got)))||(got==Ty.NULL&&expected.klass!=null)||(got.klass!=null&&expected.klass!=null&&subtype(got.klass,expected.klass));}
    void require(Ty got,Ty expected,Node n){if(!assignable(got,expected))throw error(n,"expected "+expected+", found "+got);}
    void requireValue(Ty t,Node n){if(t==Ty.VOID||t==Ty.UNKNOWN)throw error(n,"expression does not produce a resolved value");}
    int slot(String name,Node n){Integer old=slots.get(name);if(old!=null)return old;if(slots.size()>=FRAME/8)throw error(n,"bootstrap frame slot budget exceeded");int next=frameBytes;frameBytes+=8;slots.put(name,next);return next;}
    void reset(String ret){expectedReturn=null;currentClass=null;slots=new LinkedHashMap<>();types=new LinkedHashMap<>();assigned=new LinkedHashSet<>();returnLabel=ret;loops.clear();}
    String hotLocal;
    void readLocal(int reg,String name){if(name.equals(hotLocal))mov(reg,18);else ld(reg,29,slots.get(name));}
    void bind(String name,Ty t,Node n){if(name.equals("this"))throw error(n,"cannot rebind this");requireValue(t,n);if(consts.containsKey(name))throw error(n,"cannot assign to constant "+name);Ty prev=types.putIfAbsent(name,t);if(prev!=null&&!assignable(t,prev))throw error(n,"inconsistent type for "+name);st(0,29,slot(name,n));initOwnership(name,t);if(name.equals(hotLocal))mov(18,0);assigned.add(name);}
    // A fresh private array can be updated until a value read may publish
    // it. Keep the witness in the frame so paths, exceptions and loops agree.
    void initOwnership(String name,Ty t){
        if(optLevel>=2&&(t.element!=null||t.mapValue!=null)){
            if(!uniqueSlots.containsKey(name)){uniqueSlots.put(name,frameBytes);frameBytes+=8;}
            st(31,29,uniqueSlots.get(name));
        }
    }
    Ty load(String name,Node n){
        Integer flag=uniqueSlots.get(name);
        if(flag!=null)st(31,29,flag);
        return borrow(name,n);
    }
    Ty borrow(String name,Node n){if(!assigned.contains(name))throw error(n,"variable not definitely assigned: "+name);readLocal(0,name);return types.get(name);}
    void numberLiteral(long x){if(x>=-(1L<<62)&&x<(1L<<62))imm(0,(x<<1)|1);else{imm(0,x);call("num_encode");}}
    void numberLiteral(BigInteger x,Node n){
        try{numberLiteral(x.longValueExact());return;}catch(ArithmeticException ignored){}
        BigInteger mag=x.abs();int limbs=(mag.bitLength()+31)/32;
        if(limbs>(heapEnd-HEAP_START)/8-4)throw error(n,"integer literal exceeds configured heap capacity");
        imm(0,limbs+1L);call("alloc_array");imm(1,x.signum());st(1,0,0);imm(1,limbs);st(1,0,8);
        byte[] bytes=mag.toByteArray();
        for(int i=0;i<limbs;i++){long word=0;for(int j=0;j<4;j++){int at=bytes.length-1-4*i-j;if(at>=0)word|=(bytes[at]&255L)<<(8*j);}imm(1,word);imm(2,16+8L*i);add(2,0,2);st(1,2,0);}
    }
    Ty value(Object v,Node n){if(v instanceof BigInteger x){numberLiteral(x,n);return Ty.INT;}if(v instanceof Fraction f){numberLiteral(f.numerator(),n);push(0);numberLiteral(f.denominator(),n);push(0);imm(0,2);call("alloc_array");pop(2);pop(1);st(31,0,0);st(1,0,8);st(2,0,16);return Ty.INT;}if(v instanceof Boolean q){imm(0,q?1:0);return Ty.BOOL;}if(v instanceof String str){stringLiteral(str,n);return Ty.STRING;}throw error(n,"runtime object not implemented");}
    Ty expr(Node n){return switch(n.tag()){
        case "number" -> value(a.evaluate(n),n);
        case "boolean" -> value(Boolean.valueOf(n.value()),n);
        case "string" -> value(n.value(),n);
        case "name" -> consts.containsKey(n.value())?value(consts.get(n.value()),n):load(n.value(),n);
        case "null","typednull" -> {imm(0,0);yield n.tag().equals("null")?Ty.NULL:namedClass(n).type;}
        case "emptyobjects" -> {
            Ty type=arrayOf(namedClass(n).type,n);
            imm(0,0);call("alloc_array");yield type;
        }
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
        default -> throw error(n,"runtime expression not implemented: "+n.tag());
    };}
    Klass klass(Ty t,Node n){if(t.klass==null)throw error(n,"expected object, found "+t);return t.klass;}
    Klass namedClass(Node n){Klass k=classes.get(n.value());if(k==null)throw error(n,"unknown class: "+n.value());return k;}
    Field field(Klass k,String name,Klass caller,Node n){
        Field f=k.fields.get(name);if(f==null)throw error(n,"unknown field "+k.name+"."+name);
        if(!f.exported&&caller!=f.owner)throw error(n,"private field "+f.owner.name+"."+name);return f;
    }
    Method method(Klass k,String name,int arity,Klass caller,Node n){
        Method m=k.methods.get(name+"/"+arity);
        if(m==null)throw error(n,"unknown method "+k.name+"."+name+"/"+arity);
        if(!m.exported&&caller!=m.function.owner)throw error(n,"private method "+m.function.owner.name+"."+name);return m;
    }
    void alive(int reg){zeroCmp(reg);bc(EQ,"null_trap");ld(17,reg,0);zeroCmp(17);bc(EQ,"object_trap");}
    Klass superBase(Klass caller,Node n){if(caller==null||caller.base==null)throw error(n,"super requires a derived class method");return caller.base;}
    Klass fieldClass(Node n,Klass receiver,Klass caller){return n.tag().equals("supermember")?superBase(caller,n):receiver;}
    Ty member(Node n){Klass k=klass(expr(n.children().get(0)),n);Field f=field(fieldClass(n,k,currentClass),n.value(),currentClass,n);alive(0);ld(0,0,f.offset);return f.type;}
    void fieldAssign(Node n,Node l,Node r){
        Klass k=klass(expr(l.children().get(0)),l);Field f=field(fieldClass(l,k,currentClass),l.value(),currentClass,l);alive(0);push(0);Ty t;
        if(n.value().equals("="))t=expr(r);
        else{ld(0,0,f.offset);push(0);Ty rhs=expr(r);pop(1);t=bop(n.value().substring(0,1),f.type,rhs,n);}
        require(t,f.type,n);pop(1);alive(1);st(0,1,f.offset);
    }
    Ty fieldIncrement(Node n,Node l){
        Klass k=klass(expr(l.children().get(0)),l);Field f=field(fieldClass(l,k,currentClass),l.value(),currentClass,l);require(f.type,Ty.INT,n);alive(0);push(0);ld(0,0,f.offset);
        boolean post=n.tag().equals("postfix");if(post)push(0);
        mov(1,0);numberLiteral(1);bop(n.value().equals("++")?"+":"-",Ty.INT,Ty.INT,n);
        ld(1,31,post?16:0);alive(1);st(0,1,f.offset);if(post)pop(0);addi(31,31,16);return Ty.INT;
    }
    Ty newObject(Node n){
        Klass k=namedClass(n);int count=n.children().size();Method init=k.methods.get("init/"+count);
        if(init==null&&(count!=0||k.methods.keySet().stream().anyMatch(x->x.startsWith("init/"))))throw error(n,"no matching constructor for "+k.name);
        if(init!=null&&!init.exported&&currentClass!=k)throw error(n,"private constructor "+k.name);
        List<Ty> args=new ArrayList<>();args.add(k.type);
        for(Node a:n.children()){Ty t=expr(a);requireValue(t,a);args.add(t);push(0);}
        imm(0,k.fields.size()+1);call("alloc_array");imm(1,1);st(1,0,0);imm(1,k.id);st(1,0,8);push(0);
        Klass caller=currentClass;
        for(Field f:k.fields.values()){currentClass=f.owner;require(expr(f.initial),f.type,f.initial);ld(1,31,0);st(0,1,f.offset);}
        currentClass=caller;
        pop(0);
        if(count>=8){
            push(0);
            int bytes=((count-7)*8+15)&~15;
            subi(31,31,bytes);checkStack();
            for(int i=1;i<=count;i++){
                ld(i<8?i:9,31,bytes+16*(count+1-i));
                if(i>=8)st(9,31,8*(i-8));
            }
            call(methodUnit(init,args,n).label);
            finishCall(bytes);pop(0);finishCall(16*count);
            return k.type;
        }
        for(int i=count;i>=1;i--)pop(i);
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
        String present=fresh("present");zeroCmp(0);bc(NE,present);stringLiteral("null",n);branch(done);label(present);
        ld(16,0,8);for(Klass c:candidates){String l=fresh("type_case");cases.add(l);imm(17,c.id);cmp(16,17);bc(EQ,l);}
        branch("object_trap");
        for(int i=0;i<cases.size();i++){label(cases.get(i));stringLiteral(candidates.get(i).name,n);branch(done);}label(done);
    }
    Ty invokeMethod(Node n){
        int count=n.children().size()-1;Ty receiver=expr(n.children().get(0));if(capability(receiver))return capMethod(n,receiver);Klass k=klass(receiver,n);
        if(Set.of("destroy","exists","type").contains(n.value())){
            if(count!=0)throw error(n,"object lifecycle method takes no arguments");
            switch(n.value()){
                case "destroy"->{zeroCmp(0);bc(EQ,"null_trap");imm(1,0);st(1,0,0);return Ty.VOID;}
                case "exists"->{String done=fresh("exists_done");zeroCmp(0);bc(EQ,done);ld(0,0,0);zeroCmp(0);cset(0,NE);label(done);return Ty.BOOL;}
                default->{dispatchType(k,n);return Ty.STRING;}
            }
        }
        if(n.value().equals("init"))throw error(n,"constructor can only be invoked by new");
        Method m=method(k,n.value(),count,currentClass,n);alive(0);push(0);
        List<Ty> args=new ArrayList<>();args.add(k.type);
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
        int cleanup=prepareCall(count+1);alive(0);
        Unit base=methodUnit(m,args,n);
        if(!m.exported){call(base.label);finishCall(cleanup);return base.result;}
        // Closed-world dispatch uses the actual class tag.
        List<Klass> candidates=descendants(k);List<Unit> targets=new ArrayList<>();List<String> cases=new ArrayList<>();
        for(Klass c:candidates){Unit u=methodUnit(method(c,n.value(),count,currentClass,n),args,n);if(!assignable(u.result,base.result))throw error(n,"incompatible override return type");targets.add(u);cases.add(fresh("dispatch_case"));}
        String done=fresh("dispatch_end");ld(16,0,8);
        for(int i=0;i<cases.size();i++){imm(17,candidates.get(i).id);cmp(16,17);bc(EQ,cases.get(i));}
        branch("object_trap");
        for(int i=0;i<cases.size();i++){label(cases.get(i));call(targets.get(i).label);branch(done);}label(done);finishCall(cleanup);return base.result;
    }
    Method superTarget(Klass caller,Node n,int count){
        Klass base=superBase(caller,n);
        if(n.tag().equals("supercall")){
            Method m=base.methods.get("init/"+count);
            if(m==null){if(count!=0||base.methods.keySet().stream().anyMatch(x->x.startsWith("init/")))throw error(n,"no matching base constructor");return null;}
            if(!m.exported)throw error(n,"private base constructor");return m;
        }
        return method(base,n.value(),count,caller,n);
    }
    Ty invokeSuper(Node n){
        int count=n.children().size()-1;Method m=superTarget(currentClass,n,count);
        Ty receiver=expr(n.children().get(0));alive(0);push(0);List<Ty> args=new ArrayList<>();args.add(receiver);
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
        int cleanup=prepareCall(count+1);alive(0);
        if(m==null)return Ty.VOID;Unit u=methodUnit(m,args,n);call(u.label);finishCall(cleanup);return u.result;
    }
    void capArity(Node n,String name,int count){
        if(name.equals("CPU.start")){
            if(tasks==null||tasks.secondary==null||count!=0)throw error(n,"CPU.start() requires --worker");
            return;
        }
        if(name.startsWith("IRQ.")){
            if(!timer()||!mmuEnabled||!hardware.contains("spi")||count!=(name.equals("IRQ.wait")?2:1))
                throw error(n,"IRQ requires timer,spi, MMU and correct arity");
            return;
        }
        if(name.startsWith("Pages.")){
            if(tasks==null||count!=Pages.arity(name))throw error(n,"page operation requires tasks and correct arity");
            return;
        }
        if(name.equals("CPU.yield")){
            if(!user||count!=0)throw error(n,"CPU.yield() requires an EL0 task");
            return;
        }
        if(name.equals("Timer.waitDevice")&&!hardware.contains("uart0"))throw error(n,"requires uart0");
        if(name.startsWith("Shared.")){
            int arity=switch(name){case "Shared.fence"->0;case "Shared.load"->1;default->2;};
            if((!user&&!worker&&tasks==null)||count!=arity)throw error(n,"shared page requires tasks and correct arity");
            return;
        }
        if(name.startsWith("CPU.map")||name.startsWith("CPU.unmap")){
            if(tasks==null||count!=0||name.endsWith("B")&&tasks.code[1]==null)throw error(n,"missing task or unexpected argument");
            return;
        }
        if(Set.of("CPU.create","CPU.resume","CPU.release").contains(name)){
            int expected=name.equals("CPU.create")?0:name.equals("CPU.resume")?2:1;
            if(tasks==null||count!=expected)throw error(n,"missing task template or wrong arity");
            return;
        }
        if(name.startsWith("CPU.resume")||name.equals("CPU.value")){
            if(tasks==null||name.endsWith("B")&&tasks.code[1]==null)throw error(n,"missing EL0 task");
            if(count!=(name.equals("CPU.value")?0:1))throw error(n,"wrong task argument count");
            return;
        }
        if((name.startsWith("Timer.")||name.startsWith("CPU."))&&(!timer()||!mmuEnabled))
            throw error(n,"requires --allow-hardware timer and --mmu on");
        boolean ok=switch(name){case "Timer.wait","Timer.waitDevice","Timer.arm"->count==1;case "Timer.interrupts","CPU.level","CPU.id"->count==0;case "Memory.allocate"->count==1||count==2;case "Memory.sizeOf","device.get","hardware.register"->count==1;case "Memory.pageSize"->count==0;default->false;};
        if(!ok)throw error(n,"wrong argument count for "+name);
    }
    void checkKnown(Ty got,Ty expected,Node n){if(got!=Ty.UNKNOWN)require(got,expected,n);}
    int deviceId(Node n,String name){
        Node arg=n.children().get(1);
        if(!arg.tag().equals("string"))throw error(n,"hardware capability name must be a literal");
        int id=switch(name){
            case "device.get"->arg.value().equals("uart0")?0:-1;
            case "hardware.register"->switch(arg.value()){case "CNTVCT_EL0"->1;case "CNTFRQ_EL0"->2;default->-1;};
            default->-1;
        };
        if(id<0)throw error(n,"unknown or forbidden hardware capability "+arg.value());
        if(!hardware.contains(id==0?"uart0":"counter"))throw error(n,"hardware capability requires explicit --allow-hardware permission");
        return id;
    }
    Ty capCallType(Node n,String name,List<Ty> args){
        capArity(n,name,args.size());
        if(name.equals("CPU.start"))return Ty.BOOL;
        if(name.startsWith("IRQ.")){
            for(Ty t:args)checkKnown(t,Ty.INT,n);
            return args.size()==1?Ty.VOID:Ty.INT;
        }
        if(name.startsWith("Pages.")){
            for(Ty t:args)checkKnown(t,Ty.INT,n);
            return args.isEmpty()?Ty.INT:Ty.BOOL;
        }
        if(name.equals("device.get")||name.equals("hardware.register")){deviceId(n,name);return name.equals("device.get")?Ty.UART:Ty.REGISTER;}
        if(name.equals("Memory.allocate")){for(Ty t:args)checkKnown(t,Ty.INT,n);return Ty.MEMORY;}
        if(name.equals("Timer.waitDevice")){checkKnown(args.getFirst(),Ty.INT,n);return Ty.INT;}
        if(name.equals("Timer.arm")||name.equals("Timer.wait")){checkKnown(args.getFirst(),Ty.INT,n);return Ty.VOID;}
        if(name.startsWith("Shared.")){
            for(Ty t:args)checkKnown(t,Ty.INT,n);
            return name.equals("Shared.store")||name.equals("Shared.fence")?Ty.VOID:Ty.INT;
        }
        if(name.startsWith("CPU.map")||name.startsWith("CPU.unmap")||name.equals("CPU.yield"))return Ty.VOID;
        if(name.equals("CPU.release")||name.equals("CPU.resume")){
            for(Ty t:args)checkKnown(t,Ty.INT,n);
            return name.equals("CPU.release")?Ty.BOOL:Ty.INT;
        }
        if(name.startsWith("CPU.resume"))checkKnown(args.getFirst(),Ty.INT,n);
        if(name.equals("Memory.sizeOf"))checkKnown(args.get(0),Ty.MEMORY,n);
        return Ty.INT;
    }
    Ty capCall(Node n,String name){
        int count=n.children().size()-1;capArity(n,name,count);if(name.equals("device.get")||name.equals("hardware.register")){imm(0,deviceId(n,name));call("device_get");return name.equals("device.get")?Ty.UART:Ty.REGISTER;}List<Ty> args=new ArrayList<>();
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
        Ty result=capCallType(n,name,args);for(int i=count-1;i>=0;i--)pop(i);
        switch(name){
            case "Memory.allocate"->{if(count==1)imm(1,17);call("region_alloc");}
            case "Memory.sizeOf"->call("region_size");
            case "Memory.pageSize"->numberLiteral(4096);
            case "CPU.start"->call("cpu_start");
            case "IRQ.wait","IRQ.signal"->new TimerIRQ(this).spi(name);
            case "Timer.waitDevice"->{call("device_wait");call("num_encode");}
            case "Timer.wait"->call("irq_wait");
            case "Timer.arm"->call("irq_arm");
            case "Timer.interrupts"->{imm(1,TimerIRQ.COUNT);ld(0,1,0);call("cap_uencode");}
            case "CPU.mapA","CPU.mapB","CPU.unmapA","CPU.unmapB"->tasks.bind(this,name);
            case "Shared.load","Shared.store","Shared.fetchAdd","Shared.fence"->UserContext.shared(this,name);
            case "CPU.yield"->emit(0xd4000041);
            case "CPU.value"->{imm(1,UserContext.VALUE);ld(0,1,0);call("cap_uencode");}
            case "Pages.allocate","Pages.free","Pages.map","Pages.unmap"->Pages.emit(this,name);
            case "CPU.create","CPU.resume","CPU.release"->tasks.dispatch(this,name);
            case "CPU.resumeA","CPU.resumeB"->{call(name.endsWith("A")?"enter0":"enter1");call("num_encode");}
            case "CPU.level"->{emit(0xd5384240);imm(1,4);udiv(0,0,1);call("num_encode");}
            case "CPU.id"->{emit(0xd53800a0);imm(1,255);andReg(0,0,1);call("num_encode");}
        }return result;
    }
    Ty capMethodType(Node n,Ty recv,List<Ty> args){
        int count=args.size();
        if(recv!=Ty.MEMORY){
            Ty result=switch(n.value()){case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;case "type"->Ty.STRING;case "read"->Ty.INT;case "readable"->{if(recv!=Ty.UART)throw error(n,"readable requires UART");yield Ty.BOOL;}case "receive"->{if(recv!=Ty.UART)throw error(n,"receive requires UART");yield Ty.INT;}case "write"->{if(recv!=Ty.UART)throw error(n,"register is read only");yield Ty.VOID;}default->throw error(n,"unknown hardware method "+n.value());};
            int expected=switch(n.value()){case "read"->recv==Ty.UART?1:0;case "write"->2;default->0;};
            if(count!=expected)throw error(n,"wrong argument count for hardware "+n.value());
            for(Ty t:args)checkKnown(t,Ty.INT,n);return result;
        }
        Ty ret=switch(n.value()){
            case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;case "type"->Ty.STRING;case "size","read"->Ty.INT;case "write"->Ty.VOID;
            default->throw error(n,"unknown memory region method "+n.value());
        };
        boolean ok=switch(n.value()){case "read"->count==1||count==2;case "write"->count==2||count==3;default->count==0;};
        if(!ok)throw error(n,"wrong argument count for memory region "+n.value());
        for(Ty t:args)checkKnown(t,Ty.INT,n);return ret;
    }
    Ty capMethod(Node n,Ty recv){
        int count=n.children().size()-1;
        if(Set.of("destroy","exists","type").contains(n.value())){
            Ty result=capMethodType(n,recv,List.of());if(count!=0)throw error(n,"lifecycle method takes no arguments");
            switch(n.value()){case "destroy"->{if(recv==Ty.MEMORY)st(31,0,0);else call("device_destroy");}case "exists"->{ld(0,0,0);zeroCmp(0);cset(0,NE);}case "type"->stringLiteral(recv.label,n);}return result;
        }
        alive(0);push(0);List<Ty> args=new ArrayList<>();
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
        Ty result=capMethodType(n,recv,args);for(int i=count;i>=0;i--)pop(i);
        if(recv!=Ty.MEMORY){call(recv==Ty.REGISTER?"register_read":n.value().equals("read")?"uart_read":n.value().equals("receive")?"uart_receive":n.value().equals("readable")?"uart_readable":"uart_write");return result;}
        switch(n.value()){
            case "size"->call("region_size");
            case "read"->{if(count==1)imm(2,3);call("region_read");}
            case "write"->{if(count==2){mov(3,2);imm(2,3);}call("region_write");}
        }return result;
    }
    Ty defaultFieldType(Node n){
        if(n.tag().equals("null"))return Ty.NULL;
        if(n.tag().equals("typednull"))return namedClass(n).type;
        if(n.tag().equals("emptyobjects"))return arrayOf(namedClass(n).type,n);
        if(n.tag().equals("funcref"))return functionType(n.value(),n);
        if(n.tag().equals("call")){String name=a.path(n.children().get(0));if(name.equals("Memory.allocate"))return Ty.MEMORY;if(name.equals("device.get")||name.equals("hardware.register")){capArity(n,name,n.children().size()-1);deviceId(n,name);return name.equals("device.get")?Ty.UART:Ty.REGISTER;}}
        if(n.tag().equals("new"))return namedClass(n).type;
        if(n.tag().equals("array")){Ty e=null;for(Node c:n.children())e=arrayElement(e,defaultFieldType(c),c);return arrayOf(e==null?Ty.INT:e,n);}
        if(n.tag().equals("map")){Ty v=null;for(Node pair:n.children()){require(defaultFieldType(pair.children().get(0)),Ty.STRING,pair);v=arrayElement(v,defaultFieldType(pair.children().get(1)),pair);}return mapOf(v==null?Ty.INT:v,n);}
        Object v=a.evaluate(n);if(a.numeric(v))return Ty.INT;if(v instanceof Boolean)return Ty.BOOL;if(v instanceof String)return Ty.STRING;throw error(n,"unsupported field default");
    }
    Node syntheticSuper(Node at){
        Node self=new Node("name","this",at.at(),List.of());
        return new Node("expression","",at.at(),List.of(new Node("supercall","",at.at(),List.of(self))));
    }
    int countTag(Node n,String tag){int count=n.tag().equals(tag)?1:0;for(Node c:n.children())count+=countTag(c,tag);return count;}
    Node constructorBody(Klass k,Node n){
        Node body=n.children().get(n.children().size()-1);int calls=countTag(body,"supercall");
        if(!n.value().equals("init")){if(calls!=0)throw error(n,"super constructor call only in init");return n;}
        if(k.base==null){if(calls!=0)throw error(n,"super constructor requires a base class");return n;}
        boolean first=!body.children().isEmpty()&&body.children().get(0).tag().equals("expression")&&body.children().get(0).children().get(0).tag().equals("supercall");
        if(calls>1||(calls==1&&!first))throw error(n,"super constructor call must be first and unique");
        if(first)return n;
        List<Node> contents=new ArrayList<>();contents.add(syntheticSuper(n));contents.addAll(body.children());
        List<Node> c=new ArrayList<>(n.children());c.set(c.size()-1,new Node("block","",body.at(),contents));return new Node("func",n.value(),n.at(),c);
    }
    void registerMethod(Klass k,Node n,boolean pub,Set<String> own){
        n=constructorBody(k,n);
        if(k.base==null&&(countTag(n,"supermethod")>0||countTag(n,"supermember")>0))throw error(n,"super requires a derived class");
        if(Set.of("destroy","exists","type").contains(n.value()))throw error(n,"reserved lifecycle method "+n.value());
        List<Node> ps=new ArrayList<>();ps.add(new Node("parameter","this",n.at(),List.of()));ps.addAll(n.children().subList(0,n.children().size()-1));
        if(ps.size()>64)throw error(n,"method supports at most 63 explicit arguments");
        Set<String> names=new HashSet<>();for(Node p:ps)if(!names.add(p.value()))throw error(p,"duplicate method parameter");
        String local=n.value()+"/"+(ps.size()-1),key=k.key+"#"+local;
        if(!own.add(local))throw error(n,"duplicate method "+local);
        Method inherited=k.methods.get(local);
        if(inherited!=null&&(!inherited.exported||!pub))throw error(n,"cannot override private method or reduce visibility: "+local);
        Function f=new Function(n,List.copyOf(ps),k,n.value().equals("init"));k.methods.put(local,new Method(n.value(),key,f,pub));functions.put(key,f);
    }
    void layout(Klass k,Set<Klass> active,Set<Klass> done){
        if(done.contains(k))return;if(!active.add(k))throw error(k.node,"cyclic inheritance");
        if(k.base!=null){layout(k.base,active,done);k.fields.putAll(k.base.fields);for(var entry:k.base.methods.entrySet())if(!entry.getKey().startsWith("init/"))k.methods.put(entry.getKey(),entry.getValue());}
        Set<String> own=new HashSet<>();
        for(Node raw:k.node.children().get(k.node.children().size()-1).children()){
            Node n=raw;boolean pub=true;if(n.tag().equals("visibility")){pub=n.value().equals("public");n=n.children().get(0);}
            if(n.tag().equals("assign")){
                String name=n.children().get(0).value();Node initial=n.children().get(1);Ty t=defaultFieldType(initial);
                if(k.fields.size()>=128)throw error(n,"class field budget exceeded");
                Field f=new Field(name,foldField(initial),t,8*(k.fields.size()+2),pub,k);
                if(k.fields.putIfAbsent(name,f)!=null)throw error(n,"duplicate field or inherited field shadowing "+name);
            }else if(n.tag().equals("func"))registerMethod(k,n,pub,own);
        }
        if(k.base!=null&&own.stream().noneMatch(x->x.startsWith("init/"))){
            Node n=new Node("func","init",k.node.at(),List.of(new Node("block","",k.node.at(),List.of())));registerMethod(k,n,true,own);
        }
        active.remove(k);done.add(k);
    }
    void registerClasses(Node program){
        for(Node n:program.children())if(n.tag().equals("class")){
            Klass k=new Klass(n,fresh("print_object"),classes.size()+1);if(classes.putIfAbsent(k.key,k)!=null)throw error(n,"duplicate class");
        }
        for(Klass k:classes.values())if(k.node.children().size()==2){k.base=classes.get(k.node.children().get(0).value());if(k.base==null)throw error(k.node,"unknown base class");}
        Set<Klass> done=new HashSet<>();for(Klass k:classes.values())layout(k,new HashSet<>(),done);
        done.clear();for(Klass k:classes.values())checkDefaultCycles(k,new HashSet<>(),done);
    }
    void defaultDependencies(Node n,Set<Klass> out){if(n.tag().equals("new"))out.add(namedClass(n));for(Node c:n.children())defaultDependencies(c,out);}
    void checkDefaultCycles(Klass k,Set<Klass> active,Set<Klass> done){
        if(done.contains(k))return;if(!active.add(k))throw error(k.node,"cyclic object field default initialization");
        Set<Klass> deps=new LinkedHashSet<>();for(Field f:k.fields.values())defaultDependencies(f.initial,deps);
        for(Klass d:deps)checkDefaultCycles(d,active,done);active.remove(k);done.add(k);
    }
    Node foldField(Node n){
        if(n.tag().equals("null")||n.tag().equals("typednull"))return n;
        if(n.tag().equals("funcref")||n.tag().equals("emptyobjects"))return n;
        if(n.tag().equals("call")&&Set.of("Memory.allocate","device.get","hardware.register").contains(a.path(n.children().get(0)))){
            List<Node> children=new ArrayList<>();children.add(n.children().get(0));for(int i=1;i<n.children().size();i++)children.add(foldField(n.children().get(i)));return new Node("call","",n.at(),children);
        }
        if(n.tag().equals("new"))return new Node("new",n.value(),n.at(),n.children().stream().map(this::foldField).toList());
        if(Set.of("array","map","entry").contains(n.tag()))return new Node(n.tag(),"",n.at(),n.children().stream().map(this::foldField).toList());
        Object v=a.evaluate(n);return new Node(v instanceof String?"string":v instanceof Boolean?"boolean":"number",v.toString(),n.at(),List.of());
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
        imm(0,n.children().size());call("alloc_array");push(0);Ty element=null;
        for(int i=0;i<n.children().size();i++){
            Node c=n.children().get(i);Ty t=expr(c);requireValue(t,c);element=arrayElement(element,t,c);
            ld(1,31,0);imm(2,i);imm(3,8);madd(1,2,3,1);st(0,1,8);
        }
        pop(0);return arrayOf(element==null?Ty.INT:element,n);
    }
    Ty mapLiteral(Node n){
        imm(0,0);call("alloc_array");Ty value=null;
        for(Node pair:n.children()){
            push(0);require(expr(pair.children().get(0)),Ty.STRING,pair);push(0);
            Ty v=expr(pair.children().get(1));requireValue(v,pair);value=arrayElement(value,v,pair);
            mov(2,0);pop(1);pop(0);call("map_put");
        }
        return mapOf(value==null?Ty.INT:value,n);
    }
    Ty index(Node n){
        Node owner=n.children().getFirst();
        Ty base=owner.tag().equals("name")&&uniqueSlots.containsKey(owner.value())?borrow(owner.value(),owner):expr(owner);
        Ty element=indexType(base,n);
        Node subscript=n.children().get(1);
        if(optLevel>=2&&base.element!=null&&optStep()){
            Long k=compactLiteral(subscript);
            if(k!=null){
                imm(1,k);call("array_get");return element;
            }
            if(subscript.tag().equals("name")&&assigned.contains(subscript.value())
                &&!consts.containsKey(subscript.value())&&types.get(subscript.value())==Ty.INT){
                ld(1,29,slot(subscript.value(),subscript));
                emit(0xf240003f);bc(EQ,"memory_trap");asr1(1,1);
                call("array_get");return element;
            }
        }
        push(0);
        require(expr(n.children().get(1)),base.mapValue==null?Ty.INT:Ty.STRING,n);if(base.mapValue==null)call("num_index");mov(1,0);pop(0);call(base.mapValue==null?"array_get":"map_get");if(base==Ty.STRING)call("string_from_cp");return element;
    }
    void indexAssign(Node n,Node l,Node r){
        List<Node> indices=new ArrayList<>();List<Ty> containers=new ArrayList<>();Node root=l;
        while(root.tag().equals("index")){indices.add(root.children().get(1));root=root.children().get(0);}
        Collections.reverse(indices);
        Ty initial;Field f=null;
        if(root.tag().equals("name"))initial=borrow(root.value(),root);
        else if(root.tag().equals("member")||root.tag().equals("supermember")){
            Klass k=klass(expr(root.children().get(0)),root);f=field(fieldClass(root,k,currentClass),root.value(),currentClass,root);alive(0);push(0);ld(0,0,f.offset);initial=f.type;
        }else throw error(l,"collection mutation requires a variable or object field");
        Ty leaf=initial;
        for(int j=0;j<indices.size();j++){
            Node i=indices.get(j);Ty container=leaf;containers.add(container);
            if(container.element==null&&container.mapValue==null)throw error(i,"collection mutation requires a mutable array or map value");
            boolean map=container.mapValue!=null;leaf=map?container.mapValue:container.element;push(0);
            require(expr(i),map?Ty.STRING:Ty.INT,i);if(!map)call("num_index");push(0);
            if(!map&&j==indices.size()-1&&n.value().equals("=")&&optLevel>=2){
                // Check before RHS effects, but do not load the overwritten value.
                ld(1,31,16);ld(2,1,0);cmp(0,2);bc(HS,"memory_trap");
            }else if(!map||j!=indices.size()-1||!n.value().equals("=")){
                mov(1,0);ld(0,31,16);call(map?"map_get":"array_get");
            }
        }
        Ty actual;
        if(n.value().equals("="))actual=expr(r);
        else{push(0);Ty rhs=expr(r);pop(1);actual=bop(n.value().substring(0,1),leaf,rhs,n);}
        require(actual,leaf,n);
        Integer flag=f==null?uniqueSlots.get(root.value()):null;
        for(int i=indices.size()-1;i>=0;i--){
            mov(2,0);pop(1);pop(0);
            if(i==0&&flag!=null&&initial.mapValue!=null){
                ld(3,29,flag);call("map_put_owned");
            }else if(i==0&&flag!=null){
                // The index and RHS may themselves publish the original.
                String copy=fresh("detach"),done=fresh("stored");
                ld(3,29,flag);zeroCmp(3);bc(EQ,copy);
                imm(3,8);madd(3,1,3,0);st(2,3,8);branch(done);
                label(copy);call("array_set");label(done);
            }else call(containers.get(i).mapValue==null?"array_set":"map_put");
        }
        if(f!=null){pop(1);alive(1);st(0,1,f.offset);}else bind(root.value(),initial,root);
        if(flag!=null)st(0,29,flag);
    }
    void foreach(Node n){
        if(consts.containsKey(n.value()))throw error(n,"foreach binding collides with constant");
        String arr=fresh("$foreach_array"),i=fresh("$foreach_index"),start=fresh("foreach"),step=fresh("step"),exit=fresh("exit");
        Ty seq=expr(n.children().get(0));Ty element=elementType(seq,n);if(seq.mapValue!=null){imm(1,0);call("map_project");seq=arrayOf(Ty.STRING,n);}bind(arr,seq,n);
        imm(0,0);bind(i,Ty.INT,n);Set<String> before=new LinkedHashSet<>(assigned);
        label(start);load(arr,n);ld(2,0,0);load(i,n);cmp(0,2);bc(HS,exit);
        mov(1,0);load(arr,n);call("array_get");if(seq==Ty.STRING)call("string_from_cp");bind(n.value(),element,n);
        loops.push(new Loop(exit,step,handlerDepth));statement(n.children().get(1));loops.pop();
        label(step);assigned=new LinkedHashSet<>(before);load(i,n);addi(0,0,1);bind(i,Ty.INT,n);branch(start);
        label(exit);assigned=before;assigned.remove(arr);assigned.remove(i);
    }
    Ty unary(Node n){Node x=n.children().get(0);String op=n.value();
        if(op.equals("++")||op.equals("--")){
            if(x.tag().equals("member")||x.tag().equals("supermember"))return fieldIncrement(n,x);
            if(!x.tag().equals("name"))throw error(n,"increment needs a local variable");
            require(load(x.value(),x),Ty.INT,x);if(n.tag().equals("postfix"))push(0);
            mov(1,0);numberLiteral(1);bop(op.equals("++")?"+":"-",Ty.INT,Ty.INT,n);bind(x.value(),Ty.INT,x);if(n.tag().equals("postfix"))pop(0);return Ty.INT;
        }
        if(op.equals("-")&&x.tag().equals("number"))return value(a.negate(a.evaluate(x),n),n);
        Ty t=expr(x);if(op.equals("#")){if(t.element==null&&t.mapValue==null&&t!=Ty.STRING)throw error(n,"length requires collection or string");ld(0,0,0);if(t.mapValue!=null){imm(1,2);udiv(0,0,1);}call("num_encode");return Ty.INT;}switch(op){case "+"->require(t,Ty.INT,n);case "-"->{require(t,Ty.INT,n);imm(1,1);imm(2,1);call("num_addsub");}case "~"->{require(t,Ty.INT,n);call("num_bit_not");}case "!","not"->{require(t,Ty.BOOL,n);zeroCmp(0);cset(0,EQ);return Ty.BOOL;}default->throw error(n,"unsupported unary operation: "+op);}return Ty.INT;
    }
    // Tagged small integers preserve signed order. Branch directly on the
    // flags for the hot loop edge, keeping exact comparison for boxed values.
    void loopTest(Node n,String exit){
        if(optLevel>=2&&n.tag().equals("binary")&&Set.of("<",">","<=",">=").contains(n.value())&&optStep()){
            Node left=n.children().get(0),right=n.children().get(1);
            Long bound=compactLiteral(right);
            if(left.tag().equals("name")&&!consts.containsKey(left.value())&&types.get(left.value())==Ty.INT&&bound!=null){
                boolean cached=left.value().equals(hotLocal)&&assigned.contains(hotLocal);
                if(!cached){load(left.value(),left);mov(1,0);}
                numberLiteral(bound);
                String slow=fresh("boxed"),body=fresh("body");
                int index=cached?18:1;
                emit(0xf240001f|(index<<5));bc(EQ,slow); // TST index,#1
                cmp(index,0);
                int fail=switch(n.value()){case "<"->GE;case ">"->LE;case "<="->GT;default->LT;};
                bc(fail,exit);branch(body);
                label(slow);if(cached)mov(1,18);call("num_compare");zeroCmp(0);bc(fail,exit);
                label(body);return;
            }
        }
        require(expr(n),Ty.BOOL,n);zeroCmp(0);bc(EQ,exit);
    }
    Ty binary(Node n){String op=n.value();
        if(optLevel>=2){Fold f=fold(n,0);if(f!=null){foldHits++;numberLiteral(f.value);return Ty.INT;}}
        Ty l=expr(n.children().get(0));
        if(op.equals("and")||op.equals("or")){require(l,Ty.BOOL,n);String done=fresh("short");zeroCmp(0);bc(op.equals("and")?EQ:NE,done);require(expr(n.children().get(1)),Ty.BOOL,n);label(done);return Ty.BOOL;}
        if(optLevel>=1&&l==Ty.INT&&optStep()){
            Long v=compactLiteral(n.children().get(1));Rewrite rewrite=v==null?null:RULES.get(new RuleKey(op,v));
            if(rewrite!=null){ruleHits++;if(rewrite==Rewrite.SQUARE){mov(1,0);call("num_mul");}return Ty.INT;}
        }
        // A frame load or tagged immediate cannot call or allocate. Keep the
        // already evaluated operand live in x1, including across timer IRQs.
        Node rhs=n.children().get(1);
        if(optLevel>=2&&l==Ty.INT&&optStep()){
            Long literal=compactLiteral(rhs);
            if(op.equals("%")&&literal!=null&&literal>0){
                ExactMod.tagged(this,literal);return Ty.INT;
            }
            if(literal!=null||(rhs.tag().equals("name")&&!consts.containsKey(rhs.value())&&types.get(rhs.value())==Ty.INT)){
                mov(1,0);
                if(literal!=null)numberLiteral(literal);else load(rhs.value(),rhs);
                return bop(op,l,Ty.INT,n);
            }
        }
        push(0);Ty r=expr(rhs);pop(1);return bop(op,l,r,n);
    }
    Ty bop(String op,Ty l,Ty r,Node n){
        if(op.equals("==")||op.equals("!=")){requireValue(l,n);requireValue(r,n);if(l==Ty.NULL&&r.klass!=null){cmp(1,0);cset(0,op.equals("==")?EQ:NE);return Ty.BOOL;}if((l.functionKey==null||r.functionKey==null)&&(l.klass==null||r.klass==null||!assignable(l,r)))require(r,l,n);if(l==Ty.INT){call("num_equal");if(op.equals("!=")){zeroCmp(0);cset(0,EQ);}return Ty.BOOL;}if(l.element!=null||l.mapValue!=null||l==Ty.STRING){call(equalLabel(l));if(op.equals("!=")){zeroCmp(0);cset(0,EQ);}return Ty.BOOL;}cmp(1,0);cset(0,op.equals("==")?EQ:NE);return Ty.BOOL;}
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
        int count=n.children().size()-1;if(count!=IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        List<Ty> args=new ArrayList<>();if(count==1){Ty t=expr(n.children().get(1));requireValue(t,n);args.add(t);}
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
        int count=n.children().size()-1;if(count!=TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        List<Ty> args=new ArrayList<>();for(int i=1;i<=count;i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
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
        int count=n.children().size()-1;if(count!=ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        List<Ty> args=new ArrayList<>();for(int i=1;i<=count;i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);if((name.equals("array.slice")&&i>=2)||(i==2&&Set.of("array.remove","array.insert").contains(name))){require(t,Ty.INT,n);call("num_index");}push(0);}
        Ty ret;
        if(callbackBuiltin(name)){
            Ty source=args.get(0),fn=args.get(1);
            if(source.element==null)throw error(n,"expected array");
            List<Ty> all=arguments(fn,List.of(source.element),n);
            Ty result=null;
            for(String key:targets(fn))result=merge(result,units.get(new Signature(key,all)).result,n,"callback results");
            ret=callbackResult(name,source,result,n);pop(1);pop(0);
            call(callbackLabels.computeIfAbsent(new CallbackKey(fn,source.element,name.equals("array.filter")),k->fresh("array_callback")));
            return ret;
        }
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
        if(n.children().size()-1!=CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        List<Ty> args=new ArrayList<>();
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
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
    record Closure(String key,List<Ty> captured){}
    final Map<Closure,Ty> closureTypes=new HashMap<>();
    final Map<Ty,List<Ty>> captures=new HashMap<>();
    Ty bindType(List<Ty> args,Node n){
        if(args.size()<2)throw error(n,"bind requires a function and captures");
        if(args.contains(Ty.UNKNOWN))return Ty.UNKNOWN;
        Ty fn=args.getFirst();
        if(fn.functionKey==null||fn.functionKey.contains("|")||captures.containsKey(fn))
            throw error(n,"bind requires a single named function");
        if(args.size()-1>functions.get(fn.functionKey).params.size())throw error(n,"too many captures");
        for(Ty t:args)requireValue(t,n);
        Closure shape=new Closure(fn.functionKey,List.copyOf(args.subList(1,args.size())));
        return closureTypes.computeIfAbsent(shape,k->{
            Ty t=new Ty("CLOSURE("+functionName(k.key)+")",null,null,null,k.key);
            captures.put(t,k.captured);return t;
        });
    }
    List<String> targets(Ty t){return Arrays.asList(t.functionKey.split("[|]"));}
    Ty union(Ty a,Ty b,Node n){
        if(a==b)return a;
        if(captures.containsKey(a)||captures.containsKey(b))throw error(n,"incompatible closure environments");
        Set<String> keys=new TreeSet<>(targets(a));keys.addAll(targets(b));
        if(keys.size()>64)throw error(n,"function target limit exceeded");
        int count=functions.get(keys.iterator().next()).params.size();
        for(String key:keys)if(functions.get(key).params.size()!=count)throw error(n,"function arities differ");
        return functionTypes.computeIfAbsent(String.join("|",keys),k->new Ty("FUNCTION SET",null,null,null,k));
    }
    List<Ty> arguments(Ty fn,List<Ty> args,Node n){
        if(fn.functionKey==null)throw error(n,"expected function");
        List<Ty> all=new ArrayList<>(captures.getOrDefault(fn,List.of()));all.addAll(args);
        if(all.size()!=functions.get(targets(fn).getFirst()).params.size())throw error(n,"wrong function arity");
        return all;
    }
    // x15 holds the callable token. Emit only statically verified direct call targets.
    Ty dispatchFunction(Ty fn,List<Ty> args,Node n){
        String done=fresh("fn_done");Ty result=null;
        List<String> keys=targets(fn);
        for(String key:keys){
            Unit u=units.get(new Signature(key,args));
            if(u==null||u.result==Ty.UNKNOWN)throw error(n,"unresolved callable");
            result=merge(result,u.result,n,"callable results");
            String next=fresh("fn_next");
            if(keys.size()>1){
                imm(16,2L*functionIds.computeIfAbsent(key,k->functionIds.size()+1)+1);
                cmp(15,16);bc(NE,next);
            }
            call(u.label);
            if(keys.size()>1){branch(done);label(next);}
        }
        if(keys.size()>1)branch("trap");
        label(done);return result;
    }
    void printFunction(Ty fn){
        List<String> keys=targets(fn);
        if(keys.size()==1){text("func "+functionName(keys.getFirst()));return;}
        String done=fresh("print_fn_done");
        for(String key:keys){
            String next=fresh("print_fn_next");
            imm(16,2L*functionIds.computeIfAbsent(key,k->functionIds.size()+1)+1);
            cmp(0,16);bc(NE,next);text("func "+functionName(key));branch(done);label(next);
        }
        branch("trap");label(done);
    }
    // Arguments have already been evaluated left to right in 16-byte temporary slots.
    // Keep those roots live while copying overflow words to an aligned outgoing area.
    int prepareCall(int count) {
        if(count<=8){
            for(int i=count-1;i>=0;i--)pop(i);
            return 0;
        }
        int bytes=((count-8)*8+15)&~15;
        subi(31,31,bytes);checkStack();
        for(int i=0;i<count;i++){
            ld(i<8?i:9,31,bytes+16*(count-1-i));
            if(i>=8)st(9,31,8*(i-8));
        }
        return bytes+16*count;
    }
    void finishCall(int bytes){if(bytes>0)addi(31,31,bytes);}
    Ty invokeValue(Node n){
        Ty fn=expr(n.children().getFirst());
        push(0);
        List<Ty> prefix=captures.getOrDefault(fn,List.of());
        for(int i=0;i<prefix.size();i++){ld(9,0,8*(i+1));push(9);}
        List<Ty> args=new ArrayList<>();
        for(int i=1;i<n.children().size();i++){
            Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);
        }
        List<Ty> all=arguments(fn,args,n);
        ld(15,31,16*all.size());
        int cleanup=prepareCall(all.size());
        Ty result=dispatchFunction(fn,all,n);finishCall(cleanup+16);return result;
    }
    Ty invoke(Node n){
        String name=a.path(n.children().get(0));int count=n.children().size()-1;
        if(name.equals("bind")){
            List<Ty> args=new ArrayList<>();
            for(int i=1;i<=count;i++){args.add(expr(n.children().get(i)));if(i>1)push(0);}
            Ty result=bindType(args,n);imm(0,count-1);call("alloc_array");
            for(int i=count-1;i>0;i--){pop(9);st(9,0,i*8);}
            return result;
        }
        if(IO_BUILTINS.containsKey(name))return ioCall(n,name);
        if(TEXT_BUILTINS.containsKey(name))return textCall(n,name);
        if(ARRAY_BUILTINS.containsKey(name))return arrayCall(n,name);
        if(CORE_BUILTINS.containsKey(name))return coreCall(n,name);
        if(name.startsWith("native.")){
            nativeArity(name,count,n);
            boolean signed=nativeObject.exports.get(name).signed();
            for(int i=1;i<=count;i++){
                require(expr(n.children().get(i)),Ty.INT,n);call(signed?"cap_i64":"cap_u64");push(0);
            }
            int cleanup=prepareCall(count);call(name);finishCall(cleanup);
            call(signed?"num_encode":"cap_uencode");return Ty.INT;
        }
        if(CAP_BUILTINS.contains(name))return capCall(n,name);
        if(STRING_BUILTINS.containsKey(name)){
            if(count!=STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            if(name.equals("string")){Ty t=expr(n.children().get(1));toStringValue(t,n);return Ty.STRING;}
            if(name.equals("string.fromCodePoint")){require(expr(n.children().get(1)),Ty.INT,n);call("num_cp");call("string_from_cp");return Ty.STRING;}
            require(expr(n.children().get(1)),Ty.STRING,n);
            if(name.equals("string.length")){ld(0,0,0);call("num_encode");return Ty.INT;}
            push(0);
            if(name.equals("string.indexOf")||name.equals("string.contains")){
                require(expr(n.children().get(2)),Ty.STRING,n);mov(1,0);pop(0);call("string_index_of");
                if(name.equals("string.contains")){zeroCmp(0);cset(0,GE);return Ty.BOOL;}call("num_encode");return Ty.INT;
            }
            require(expr(n.children().get(2)),Ty.INT,n);call("num_index");
            if(name.equals("string.codePointAt")){mov(1,0);pop(0);call("array_get");call("num_encode");return Ty.INT;}
            push(0);require(expr(n.children().get(3)),Ty.INT,n);call("num_index");mov(2,0);pop(1);pop(0);call("string_slice");return Ty.STRING;
        }
        if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and value");require(expr(n.children().get(1)),Ty.INT,n);call("num_index");push(0);Ty t=expr(n.children().get(2));requireValue(t,n);mov(1,0);pop(0);call("array_fill");return arrayOf(t,n);}
        if(MAP_BUILTINS.containsKey(name)){
            if(count!=MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
            List<Ty> args=new ArrayList<>();for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
            Ty result=mapCallType(name,args,n);for(int i=count-1;i>=0;i--)pop(i);
            switch(name){
                case "map.empty"->{imm(0,0);call("alloc_array");}
                case "map.keys","map.values"->{imm(1,name.equals("map.keys")?0:1);call("map_project");}
                default->call(name.replace('.','_'));
            }return result;
        }
        if(!functions.containsKey(name+"/"+count))throw error(n,"unresolved runtime function: "+name+"/"+count);
        List<Ty> args=new ArrayList<>();
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n.children().get(i));args.add(t);push(0);}
        Unit u=units.get(new Signature(name+"/"+count,args));
        if(u==null||u.result==Ty.UNKNOWN)throw error(n,"unresolved specialization: "+name+args);
        int cleanup=prepareCall(count);call(u.label);finishCall(cleanup);return u.result;
    }
    void schedule(Unit u){if(queued.add(u))pending.addLast(u);}
    final Map<String,Integer> signatureCounts=new HashMap<>();
    Unit specialize(String key,List<Ty> args,Node site){
        Signature sig=new Signature(key,args);Unit old=units.get(sig);if(old!=null)return old;
        if(units.size()>=4096||signatureCounts.merge(key,1,Integer::sum)>512)
            throw error(site,"specialization budget exceeded (512 per overload, 4096 total)");
        Function f=functions.get(key);if(f==null)throw error(site,"unresolved runtime function: "+key);
        Unit u=new Unit(f,args,fresh("fn"),f.node.children().get(f.node.children().size()-1));
        units.put(sig,u);schedule(u);return u;
    }
    Ty merge(Ty l,Ty r,Node n,String what){
        if(l==null||l==Ty.UNKNOWN)return r;if(r==null||r==Ty.UNKNOWN)return l;
        if(l.functionKey!=null&&r.functionKey!=null)return union(l,r,n);
        if(l==Ty.NULL&&r.klass!=null)return r;if(r==Ty.NULL&&l.klass!=null)return l;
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
        Infer(Unit u){owner=u;if(u.function!=null)for(int i=0;i<u.args.size();i++)vars.put(u.function.params.get(i).value(),u.args.get(i));}
        void tick(Node n){if(--inferenceBudget<0)throw error(n,"type inference budget exceeded");}
        Ty constant(Object v,Node n){if(a.numeric(v))return Ty.INT;if(v instanceof Boolean)return Ty.BOOL;if(v instanceof String)return Ty.STRING;throw error(n,"runtime object not implemented");}
        void put(String k,Ty t,Node n){if(t==Ty.VOID)throw error(n,"cannot bind a void result");Ty old=vars.get(k);vars.put(k,old!=null&&assignable(t,old)?old:merge(old,t,n,"type for "+k));}
        Ty inferCall(Ty fn,List<Ty> args,Node n){
            List<Ty> all=arguments(fn,args,n);Ty result=null;
            for(String key:targets(fn)){
                Unit u=specialize(key,all,n);u.users.add(owner);
                result=merge(result,u.result,n,"callable results");
            }
            return result;
        }
        Ty expression(Node n){
            tick(n);return switch(n.tag()){
                case "number"->Ty.INT;
                case "boolean"->Ty.BOOL;
                case "string"->Ty.STRING;
                case "name"->consts.containsKey(n.value())?constant(consts.get(n.value()),n):vars.getOrDefault(n.value(),Ty.UNKNOWN);
                case "null"->Ty.NULL;
                case "typednull"->namedClass(n).type;
                case "emptyobjects"->arrayOf(namedClass(n).type,n);
                case "funcref"->referenceType(n);
                case "valuecall"->{Ty fn=expression(n.children().get(0));List<Ty> args=new ArrayList<>();for(int i=1;i<n.children().size();i++)args.add(expression(n.children().get(i)));if(fn==Ty.UNKNOWN||args.contains(Ty.UNKNOWN))yield Ty.UNKNOWN;if(args.contains(Ty.VOID))throw error(n,"void argument to function value");yield inferCall(fn,args,n);}
                case "array"->{Ty e=null;for(Node c:n.children())e=arrayElement(e,expression(c),c);yield arrayOf(e==null?Ty.INT:e,n);}
                case "map"->{Ty v=null;for(Node pair:n.children()){Ty key=expression(pair.children().get(0));if(key!=Ty.UNKNOWN)require(key,Ty.STRING,pair);v=arrayElement(v,expression(pair.children().get(1)),pair);}yield mapOf(v==null?Ty.INT:v,n);}
                case "index"->{Ty b=expression(n.children().get(0));expression(n.children().get(1));yield indexType(b,n);}
                case "unary","postfix"->{expression(n.children().get(0));yield Set.of("!","not").contains(n.value())?Ty.BOOL:Ty.INT;}
                case "binary"->{Ty l=expression(n.children().get(0)),r=expression(n.children().get(1));yield Set.of("==","!=","<",">","<=",">=","and","or").contains(n.value())?Ty.BOOL:n.value().equals("+")?plusType(l,r):Ty.INT;}
                case "call"->callType(n);
                case "methodcall"->methodType(n);
                case "supercall","supermethod"->superType(n);
                case "new"->newType(n);
                case "member","supermember"->{Ty t=expression(n.children().get(0));yield t==Ty.UNKNOWN?Ty.UNKNOWN:field(fieldClass(n,klass(t,n),caller()),n.value(),caller(),n).type;}
                default->throw error(n,"runtime expression not implemented: "+n.tag());
            };
        }
        Klass caller(){return defaultOwner!=null?defaultOwner:owner.function==null?null:owner.function.owner;}
        Ty useMethod(Method m,List<Ty> args,Node n){
            if(args.contains(Ty.VOID))throw error(n,"void result cannot be a method argument");
            if(args.contains(Ty.UNKNOWN))return Ty.UNKNOWN;
            Unit callee=specialize(m.key,receiverArgs(m,args),n);callee.users.add(owner);return callee.result;
        }
        Ty newType(Node n){
            Klass k=namedClass(n);List<Ty> args=new ArrayList<>();args.add(k.type);for(Node a:n.children())args.add(expression(a));
            Klass saved=defaultOwner;for(Field f:k.fields.values()){defaultOwner=f.owner;expression(f.initial);}defaultOwner=saved;
            Method init=k.methods.get("init/"+n.children().size());
            if(init==null){if(!n.children().isEmpty()||k.methods.keySet().stream().anyMatch(x->x.startsWith("init/")))throw error(n,"no matching constructor for "+k.name);}
            else{if(!init.exported&&caller()!=k)throw error(n,"private constructor "+k.name);Ty t=useMethod(init,args,n);if(t!=Ty.VOID&&t!=Ty.UNKNOWN)throw error(n,"constructor must not return a value");}
            return k.type;
        }
        Ty methodType(Node n){
            Ty recv=expression(n.children().get(0));List<Ty> args=new ArrayList<>();args.add(recv);
            for(int i=1;i<n.children().size();i++)args.add(expression(n.children().get(i)));
            if(recv==Ty.UNKNOWN)return Ty.UNKNOWN;if(capability(recv))return capMethodType(n,recv,args.subList(1,args.size()));Klass k=klass(recv,n);int count=args.size()-1;
            if(Set.of("destroy","exists","type").contains(n.value())){
                if(count!=0)throw error(n,"object lifecycle method takes no arguments");
                return switch(n.value()){case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;default->Ty.STRING;};
            }
            if(n.value().equals("init"))throw error(n,"constructor can only be invoked by new");
            Method m=method(k,n.value(),count,caller(),n);Ty result=useMethod(m,args,n);
            if(m.exported)for(Klass c:descendants(k)){
                Ty r=useMethod(method(c,n.value(),count,caller(),n),args,n);
                if(r!=Ty.UNKNOWN&&result!=Ty.UNKNOWN&&!assignable(r,result))throw error(n,"incompatible override return type");
            }
            return result;
        }
        Ty superType(Node n){
            List<Ty> args=new ArrayList<>();for(Node c:n.children())args.add(expression(c));
            Method m=superTarget(caller(),n,args.size()-1);return m==null?Ty.VOID:useMethod(m,args,n);
        }
        Ty callType(Node n){
            String name=a.path(n.children().get(0));int count=n.children().size()-1;
            List<Ty> args=new ArrayList<>();
            for(int i=1;i<n.children().size();i++)args.add(expression(n.children().get(i)));
            if(name.equals("bind"))return bindType(args,n);
            if(STRING_BUILTINS.containsKey(name)){if(count!=STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);return name.equals("string.contains")?Ty.BOOL:Set.of("string.length","string.codePointAt","string.indexOf").contains(name)?Ty.INT:Ty.STRING;}
            if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and value");return arrayOf(args.get(1),n);}
            if(MAP_BUILTINS.containsKey(name)){if(count!=MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);return mapCallType(name,args,n);}
            if(IO_BUILTINS.containsKey(name))return ioCallType(name,args,n);
            if(TEXT_BUILTINS.containsKey(name))return textCallType(name,args,n);
            if(ARRAY_BUILTINS.containsKey(name)){
                if(callbackBuiltin(name)){if(count!=2)throw error(n,"wrong argument count for "+name);Ty source=args.get(0),fn=args.get(1);if(source==Ty.UNKNOWN||fn==Ty.UNKNOWN)return Ty.UNKNOWN;if(source.element==null)throw error(n,"expected ARRAY for "+name);return callbackResult(name,source,inferCall(fn,List.of(source.element),n),n);}
                return arrayCallType(name,args,n);
            }
            if(CORE_BUILTINS.containsKey(name))return coreType(name,args,n);
            if(name.startsWith("native.")){
                nativeArity(name,count,n);
                for(Ty t:args)checkKnown(t,Ty.INT,n);
                return Ty.INT;
            }
            if(CAP_BUILTINS.contains(name))return capCallType(n,name,args);
            String key=name+"/"+count;
            if(!functions.containsKey(key))throw error(n,"unresolved runtime function: "+key);
            if(args.contains(Ty.VOID))throw error(n,"void result cannot be a function argument");
            if(args.contains(Ty.UNKNOWN))return Ty.UNKNOWN;
            Unit callee=specialize(key,args,n);callee.users.add(owner);return callee.result;
        }
        void stmt(Node n){
            tick(n);
            switch(n.tag()){
                case "program","block"->{for(Node c:n.children())stmt(c);}
                case "assign"->{Node l=n.children().get(0);Ty t=expression(n.children().get(1));if(l.tag().equals("name"))put(l.value(),n.value().equals("=")?t:n.value().equals("+=")?plusType(vars.getOrDefault(l.value(),Ty.UNKNOWN),t):Ty.INT,n);else if(l.tag().equals("index")||l.tag().equals("member")||l.tag().equals("supermember"))expression(l);else throw error(n,"assignment requires a local variable or array element");}
                case "expression"->{Node x=n.children().get(0);if(x.tag().equals("call")){
                    String name=a.path(x.children().get(0));
                    if(Set.of("io.print","io.println").contains(name)){if(x.children().size()!=2)throw error(x,"expected one argument");Node v=x.children().get(1);if(staticValue(v).isEmpty())expression(v);break;}
                    if(name.equals("hardware.halt")){if(x.children().size()!=1)throw error(x,"halt takes no arguments");break;}
                }expression(x);}
                case "if"->{expression(n.children().get(0));stmt(n.children().get(1));if(n.children().size()>2)stmt(n.children().get(2));}
                case "while"->{expression(n.children().get(0));stmt(n.children().get(1));}
                case "for"->{stmt(n.children().get(0));expression(n.children().get(1));stmt(n.children().get(3));stmt(n.children().get(2));}
                case "foreach"->{Ty seq=expression(n.children().get(0));put(n.value(),elementType(seq,n),n);stmt(n.children().get(1));}
                case "return"->{if(owner.function==null)throw error(n,"return outside function");Ty t=n.children().isEmpty()?Ty.VOID:expression(n.children().get(0));if(!n.children().isEmpty()&&t==Ty.VOID)throw error(n,"cannot return a void expression");result=merge(result,t,n,"return types");}
                case "try"->{put(n.value(),Ty.STRING,n);stmt(n.children().get(0));stmt(n.children().get(1));}
                case "throw"->{checkKnown(expression(n.children().get(0)),Ty.STRING,n);}
                case "break","continue","empty"->{}
                default->throw error(n,"native statement not implemented: "+n.tag());
            }
        }
        Ty run(){stmt(owner.body);return result==null?Ty.VOID:result;}
    }
    void shapeCheck(Node n){
        if(n.tag().equals("call")){
            String name=a.path(n.children().get(0));int count=n.children().size()-1;
            if(Set.of("io.print","io.println").contains(name)){if(count!=1)throw error(n,"expected one argument");}
            else if(name.equals("bind")){if(count<2)throw error(n,"bind needs captures");}
            else if(name.equals("hardware.halt")){if(count!=0)throw error(n,"halt takes no arguments");}
            else if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and integer value");}
            else if(STRING_BUILTINS.containsKey(name)){if(count!=STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(MAP_BUILTINS.containsKey(name)){if(count!=MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(IO_BUILTINS.containsKey(name)){if(count!=IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(TEXT_BUILTINS.containsKey(name)){if(count!=TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(ARRAY_BUILTINS.containsKey(name)){if(count!=ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(CORE_BUILTINS.containsKey(name)){if(count!=CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(name.startsWith("native."))nativeArity(name,count,n);
            else if(CAP_BUILTINS.contains(name)){
                List<Ty> known=new ArrayList<>();
                for(int i=1;i<=count;i++)known.add(switch(n.children().get(i).tag()){
                    case "number"->Ty.INT;case "boolean"->Ty.BOOL;case "string"->Ty.STRING;
                    case "null"->Ty.NULL;default->Ty.UNKNOWN;
                });
                capCallType(n,name,known);
            }
            else if(!functions.containsKey(name+"/"+count))throw error(n,"unresolved runtime function: "+name+"/"+count);
            for(int i=1;i<n.children().size();i++)shapeCheck(n.children().get(i));return;
        }
        if(!Set.of("block","assign","expression","if","while","for","foreach","return","break","continue","empty","number","boolean","string","name","array","map","entry","index","unary","postfix","binary","member","methodcall","new","supermember","supermethod","supercall","funcref","emptyobjects","typednull","null","try","throw","valuecall").contains(n.tag()))
            throw error(n,"native node not implemented: "+n.tag());
        for(Node c:n.children())shapeCheck(c);
    }
    void infer(Node program){
        List<Node> init=program.children().stream().filter(n->!Set.of("func","const","class").contains(n.tag())).toList();
        Unit root=new Unit(null,List.of(),"entry",new Node("program","",program.at(),init));schedule(root);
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
        if(t==Ty.NULL){text("null");return;}
        requireValue(t,n);
        if(t==Ty.INT)call("printnum");else if(t==Ty.ARRAY)call("printarray");else if(t.element!=null||t.mapValue!=null){imm(1,8);imm(2,0);call(arrayPrintLabel(t));}else if(t==Ty.STRING)call("printstring");
        else if(t==Ty.MEMORY)call("print_region");
        else if(t==Ty.UART||t==Ty.REGISTER)call("print_device");
        else if(t.functionKey!=null)printFunction(t);
        else if(t.klass!=null){imm(1,8);imm(2,0);call(t.klass.printLabel);}
        else{String no=fresh("false"),done=fresh("boolend");zeroCmp(0);bc(EQ,no);text("true");branch(done);label(no);text("false");label(done);}
    }
    void print(Node n){Optional<Object> v=staticValue(n);if(v.isPresent()){text(v.get().toString());return;}printValue(expr(n),n);}
    void objectRuntime(){
        label("print_null");push(30);text("null");pop(30);emit(0xd65f03c0);
        // Bounded, side-effect-free representation. Method bodies are never invoked.
        for(Klass k:classes.values()){
            label(k.printLabel);zeroCmp(0);bc(EQ,"print_null");ld(16,0,8);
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
        label("null_trap");text("Virel trap: null object reference\r\n");branch("halt");
        label("object_trap");text("Virel trap: destroyed object reference\r\n");branch("halt");
    }
    void callStatement(Node n){String name=a.path(n.children().get(0));if(name.equals("io.print")||name.equals("io.println")){if(n.children().size()!=2)throw error(n,"expected one argument");print(n.children().get(1));if(name.equals("io.println"))text("\r\n");return;}if(name.equals("hardware.halt")){if(n.children().size()!=1)throw error(n,"halt takes no arguments");branch("halt");return;}expr(n);}
    void statement(Node n){switch(n.tag()){
        case "program","block"->{for(Node x:n.children())statement(x);}
        case "assign"->{Node l=n.children().get(0),r=n.children().get(1);if(l.tag().equals("index")){indexAssign(n,l,r);break;}if(l.tag().equals("member")||l.tag().equals("supermember")){fieldAssign(n,l,r);break;}if(!l.tag().equals("name"))throw error(l,"assignment requires a local variable or array element");Ty t;if(n.value().equals("="))t=expr(r);else{Ty old=load(l.value(),l);push(0);Ty next=expr(r);pop(1);t=bop(n.value().substring(0,1),old,next,n);}bind(l.value(),t,l);
            if(uniqueSlots.containsKey(l.value())&&n.value().equals("=")&&
               (r.tag().equals("array")||r.tag().equals("map")||
                r.tag().equals("call")&&"array.fill".equals(a.path(r.children().getFirst()))))
                st(0,29,uniqueSlots.get(l.value()));}
        case "expression"->{Node x=n.children().get(0);if(x.tag().equals("call"))callStatement(x);
            else if(optLevel>=1&&x.tag().equals("postfix")&&x.children().getFirst().tag().equals("name"))
                unary(new Node("unary",x.value(),x.at(),x.children()));
            else expr(x);}
        case "if"->{require(expr(n.children().get(0)),Ty.BOOL,n);String no=fresh("else"),end=fresh("ifend");zeroCmp(0);bc(EQ,no);Set<String> before=new LinkedHashSet<>(assigned);statement(n.children().get(1));Set<String> yes=new LinkedHashSet<>(assigned);branch(end);label(no);assigned=new LinkedHashSet<>(before);if(n.children().size()>2)statement(n.children().get(2));assigned.retainAll(yes);label(end);}
        case "while"->{
            String start=fresh("while"),exit=fresh("exit");
            Set<String> before=new LinkedHashSet<>(assigned);
            if(optLevel>=2){
                int pos=a.code.size();
                if(neon)new NeonLoop(this).attempt(n,exit);
                if(a.code.size()==pos)new ModLoop(this).attempt(n,exit);
                if(a.code.size()==pos)new RegisterLoop(this).attempt(n,exit);
            }
            label(start);loopTest(n.children().get(0),exit);
            loops.push(new Loop(exit,start,handlerDepth));statement(n.children().get(1));loops.pop();
            branch(start);label(exit);assigned=before;
        }
        case "for"->{statement(n.children().get(0));Set<String> before=new LinkedHashSet<>(assigned);String start=fresh("for"),step=fresh("step"),exit=fresh("exit");label(start);loopTest(n.children().get(1),exit);loops.push(new Loop(exit,step,handlerDepth));statement(n.children().get(3));loops.pop();label(step);assigned=new LinkedHashSet<>(before);statement(n.children().get(2));branch(start);label(exit);assigned=before;}
        case "foreach"->foreach(n);
        case "try"->emitTry(n);
        case "throw"->{require(expr(n.children().get(0)),Ty.STRING,n);branch("raise_string");}
        case "break","continue"->{if(loops.isEmpty())throw error(n,"loop control outside loop");leaveHandlers(loops.peek().depth);branch(n.tag().equals("break")?loops.peek().exit:loops.peek().next);}
        case "return"->{if(returnLabel==null)throw error(n,"return outside function");if(n.children().isEmpty())require(Ty.VOID,expectedReturn,n);else{Ty t=expr(n.children().get(0));requireValue(t,n);require(t,expectedReturn,n);}leaveHandlers(0);branch(returnLabel);}
        case "empty"->{}
        default->throw error(n,"P2b native statement not implemented: "+n.tag());
    }}
    boolean returns(Node n){if(n.tag().equals("throw"))return true;if(n.tag().equals("try"))return returns(n.children().get(0))&&returns(n.children().get(1));if(n.tag().equals("return"))return true;if(n.tag().equals("block")){for(Node c:n.children())if(returns(c))return true;}return n.tag().equals("if")&&n.children().size()==3&&returns(n.children().get(1))&&returns(n.children().get(2));}
    void function(Unit u){
        Function f=u.function;Node body=u.body;
        if(u.result!=Ty.VOID&&!returns(body))throw error(f.node,"function lacks explicit value return on all paths");
        String ret=fresh("ret");reset(ret);expectedReturn=u.result;currentClass=f.owner;label(u.label);prologue();
        hotLocal=optLevel>=2&&f.owner==null?new HotLocal(this).pick(body):null;
        for(int i=0;i<f.params.size();i++){Node p=f.params.get(i);types.put(p.value(),u.args.get(i));assigned.add(p.value());if(i>=8){incoming.put(a.code.size(),i-8);ld(9,29,0);}st(i<8?i:9,29,slot(p.value(),p));initOwnership(p.value(),u.args.get(i));if(p.value().equals(hotLocal))mov(18,i<8?i:9);}
        statement(body);if(u.result!=Ty.VOID)branch("trap");label(ret);epilogue();hotLocal=null;
    }
    // A block has [byte size, allocation state, payload...].
    // Payload layout is unchanged. Metadata and the start bitmap cannot be addressed by source.
    void bitmapAddress(){
        imm(1,HEAP_START);sub(2,0,1);imm(1,8);udiv(2,2,1);
        imm(1,64);udiv(3,2,1);msub(4,3,1,2);
        imm(1,BITMAP_START);imm(5,8);madd(3,3,5,1);imm(5,1);lslv(4,5,4);
    }
    void heapRuntime(){
        // Uninitialized payload is legal only for full overwrites with no
        // intervening call, trap or safepoint. Slow allocations still clear slack.
        label("alloc_overwrite");
        imm(3,(heapEnd-HEAP_START)/8-3);cmp(0,3);bc(HI,"memory_trap");
        imm(3,8);madd(4,0,3,28);addi(4,4,24);imm(5,heapEnd);cmp(4,5);bc(HI,"alloc_slow");
        sub(3,4,28);st(3,28,0);imm(3,1);st(3,28,8);st(0,28,16);addi(0,28,16);mov(28,4);emit(0xd65f03c0);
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
        add(5,0,26);st(4,5,0);st(31,5,8);st(26,0,0);st(7,5,16);st(5,6,0);
        label("alloc_slow_init");imm(3,1);st(3,0,8);st(27,0,16);ld(4,0,0);add(4,0,4);addi(0,0,16);addi(3,0,8);
        label("alloc_slow_zero");cmp(3,4);bc(HS,"alloc_slow_done");st(31,3,0);addi(3,3,8);branch("alloc_slow_zero");
        label("alloc_slow_done");st(0,31,0);
        for(int r=0;r<31;r++)if(r!=28)ld(r,31,r*8);
        addi(31,31,256);emit(0xd65f03c0);

        // A free block's first payload word is its link. x6 points at the
        // incoming link, so a split replaces the node without another walk.
        label("find_free");imm(6,bitmapEnd);
        label("find_loop");ld(0,6,0);zeroCmp(0);bc(EQ,"find_done");
        ld(3,0,0);cmp(3,26);bc(HS,"find_take");
        addi(6,0,16);branch("find_loop");
        label("find_take");ld(7,0,16);st(7,6,0);
        label("find_done");emit(0xd65f03c0);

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

        label("gc_sweep_start");imm(19,HEAP_START);imm(22,0);imm(23,bitmapEnd);
        // Publish each coalesced run only when followed by a live block.
        // A trailing run instead goes back to the bump allocator.
        label("gc_sweep_loop");cmp(19,28);bc(HS,"gc_trim");ld(20,19,0);add(21,19,20);ld(3,19,8);imm(4,2);cmp(3,4);bc(NE,"gc_free_block");
        imm(3,1);st(3,19,8);zeroCmp(22);bc(EQ,"gc_sweep_next");
        st(22,23,0);addi(23,22,16);imm(22,0);branch("gc_sweep_next");
        label("gc_free_block");st(31,19,8);zeroCmp(22);bc(EQ,"gc_first_free");ld(3,22,0);add(3,3,20);st(3,22,0);branch("gc_sweep_next");
        label("gc_first_free");mov(22,19);
        label("gc_sweep_next");mov(19,21);branch("gc_sweep_loop");
        label("gc_trim");st(31,23,0);zeroCmp(22);bc(EQ,"gc_done");mov(28,22);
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
        label("array_fill");mov(10,1);mov(11,30);call("alloc_overwrite");ld(3,0,0);addi(4,0,8);
        if(neon)new NeonLoop(this).bulk(true);
        label("fill_loop");zeroCmp(3);bc(EQ,"fill_done");st(10,4,0);addi(4,4,8);subi(3,3,1);branch("fill_loop");label("fill_done");mov(30,11);emit(0xd65f03c0);
        // Bounds check original index, copy immutable value, update the fresh allocation.
        label("array_set");ld(3,0,0);cmp(1,3);bc(HS,"memory_trap");mov(10,0);mov(11,30);mov(12,1);mov(13,2);mov(0,3);call("alloc_overwrite");
        ld(3,0,0);addi(4,10,8);addi(5,0,8);
        if(neon)new NeonLoop(this).bulk(false);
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
        // Leaf search, preserving x9 (private map witness). Compare scalar
        // lengths before touching payloads, including empty and NUL keys.
        label("map_find");ld(2,0,0);ld(3,1,0);addi(4,0,8);imm(0,0);
        label("map_find_loop");cmp(0,2);bc(HS,"map_find_none");
        ld(5,4,0);cmp(5,1);bc(EQ,"map_found");ld(6,5,0);cmp(6,3);bc(NE,"map_next");
        mov(7,1);
        label("map_chars");zeroCmp(6);bc(EQ,"map_found");
        ld(8,5,8);ld(10,7,8);cmp(8,10);bc(NE,"map_next");
        addi(5,5,8);addi(7,7,8);subi(6,6,1);branch("map_chars");
        label("map_next");addi(0,0,2);addi(4,4,16);branch("map_find_loop");
        label("map_find_none");imm(0,-1);label("map_found");emit(0xd65f03c0);
        label("map_get");push(30);push(19);mov(19,0);call("map_find");zeroCmp(0);bc(MI,"map_missing");imm(1,8);madd(0,0,1,19);ld(0,0,16);pop(19);pop(30);emit(0xd65f03c0);
        label("map_contains");push(30);call("map_find");zeroCmp(0);cset(0,GE);pop(30);emit(0xd65f03c0);
        label("map_put");imm(3,0);label("map_put_owned");mov(9,3);push(30);for(int r=19;r<=24;r++)push(r);
        mov(19,0);mov(20,1);mov(21,2);ld(22,19,0);call("map_find");mov(23,0);zeroCmp(23);bc(GE,"map_put_existing");
        mov(23,22);addi(0,22,2);branch("map_put_alloc");label("map_put_existing");mov(0,22);
        zeroCmp(9);bc(EQ,"map_put_alloc");mov(24,19);branch("map_put_store");
        label("map_put_alloc");call("alloc_overwrite");mov(24,0);addi(3,19,8);addi(4,24,8);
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
        label("string_concat");mov(10,1);mov(12,0);mov(11,30);ld(13,10,0);ld(14,12,0);add(0,13,14);call("alloc_overwrite");
        addi(3,0,8);addi(10,10,8);addi(12,12,8);
        imm(6,4);label("concat_bulk");cmp(13,6);bc(LO,"concat_left");
        for(int k=0;k<32;k+=8){ld(4,10,k);st(4,3,k);}
        addi(10,10,32);addi(3,3,32);subi(13,13,4);branch("concat_bulk");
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
    // Both arguments remain intact for the boxed/rational fallback.
    void compactPair(String slow){
        andReg(3,0,1);emit(0xf240007f);bc(EQ,slow);
    }
    void smallAdd(){
        String slow=fresh("boxed_add"),minus=fresh("sub"),done=fresh("sum");
        compactPair(slow);
        // left=(2a+1), right-1=2b. Signed overflow is precisely a tag overflow.
        subi(3,0,1);zeroCmp(2);bc(NE,minus);
        emit(0xab030024);branch(done); // ADDS x4,x1,x3
        label(minus);emit(0xeb030024);
        label(done);bc(VS,slow);mov(0,4);emit(0xd65f03c0);
        label(slow);
    }
    void smallMultiply(){
        String slow=fresh("boxed_mul");compactPair(slow);
        subi(3,1,1);asr1(4,0);madd(5,3,4,31);
        emit(0x9b447c66); // SMULH x6,x3,x4
        emit(0x937ffca7); // ASR x7,x5,#63
        cmp(6,7);bc(NE,slow);addi(0,5,1);emit(0xd65f03c0);label(slow);
    }
    void smallRem(){
        String slow=fresh("boxed_mod");compactPair(slow);
        imm(3,1);cmp(0,3);bc(LE,"trap");zeroCmp(1);bc(MI,"trap");
        asr1(3,1);asr1(4,0);udiv(5,3,4);msub(6,5,4,3);
        add(0,6,6);addi(0,0,1);emit(0xd65f03c0);label(slow);
    }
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
        label("num_equal");compactPair("equal_fallback");cmp(1,0);cset(0,EQ);emit(0xd65f03c0);
        label("equal_fallback");push(30);call("num_compare");zeroCmp(0);cset(0,EQ);pop(30);emit(0xd65f03c0);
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
        imm(13,1L<<32);imm(14,0xffffffffL);label("num_mul_outer");cmp(25,21);bc(HS,"num_mul_done");imm(7,8);madd(8,25,7,19);ld(8,8,16);zeroCmp(8);bc(EQ,"num_mul_next");imm(26,0);imm(27,0);
        label("num_mul_inner");cmp(26,22);bc(HS,"num_mul_carry");madd(9,26,7,20);ld(10,9,16);add(11,25,26);madd(9,11,7,24);ld(11,9,16);
        madd(12,8,10,11);add(12,12,27);udiv(27,12,13);andReg(12,12,14);st(12,9,16);addi(26,26,1);branch("num_mul_inner");
        label("num_mul_carry");add(11,25,22);madd(9,11,7,24);st(27,9,16);label("num_mul_next");addi(25,25,1);branch("num_mul_outer");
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
        label("num_div_alloc");imm(5,1);cmp(22,5);bc(NE,"div_general");
        // One base-2^32 digit divisor. Before each step carry < d, so
        // carry*B+digit fits an unsigned machine word and q < B.
        cmp(26,5);bc(EQ,"div_word_start");
        addi(0,21,1);call("alloc_overwrite");mov(23,0);
        ld(3,19,0);ld(4,20,0);madd(3,3,4,31);st(3,23,0);st(21,23,8);
        label("div_word_start");ld(6,20,16);imm(7,1L<<32);imm(8,0);imm(9,8);imm(10,1);
        label("div_word_loop");zeroCmp(21);bc(EQ,"div_word_end");subi(21,21,1);
        madd(3,21,9,19);ld(4,3,16);madd(4,8,7,4);udiv(5,4,6);msub(8,5,6,4);
        cmp(26,10);bc(EQ,"div_word_loop");madd(3,21,9,23);st(5,3,16);branch("div_word_loop");
        label("div_word_end");cmp(26,10);bc(NE,"div_word_exact");
        add(0,8,8);addi(0,0,1);branch("num_div_return");
        label("div_word_exact");zeroCmp(8);bc(NE,"num_div_inexact");branch("num_div_quotient");
        label("div_general");cmp(21,22);bc(HS,"div_long");
        cmp(26,5);bc(NE,"div_short_exact");mov(0,19);branch("num_div_return");
        label("div_short_exact");imm(0,1);imm(3,1);cmp(21,3);bc(NE,"num_div_inexact");ld(3,19,16);zeroCmp(3);bc(NE,"num_div_inexact");branch("num_div_return");
        label("div_long");addi(0,21,1);call("alloc_array");mov(23,0);ld(3,19,0);ld(4,20,0);madd(3,3,4,31);st(3,23,0);st(21,23,8);
        addi(27,22,1);addi(0,27,1);call("alloc_array");mov(24,0);imm(3,1);st(3,24,0);st(27,24,8);// Highest d-1 limbs are already smaller than the d-limb divisor.
        sub(25,21,22);addi(25,25,1);imm(3,8);madd(4,25,3,19);mov(5,24);subi(6,22,1);
        label("div_prefix");ld(7,4,16);st(7,5,16);addi(4,4,8);addi(5,5,8);
        subi(6,6,1);zeroCmp(6);bc(NE,"div_prefix");imm(3,32);madd(25,25,3,31);
        label("num_div_bit");zeroCmp(25);bc(EQ,"num_div_finish");subi(25,25,1);
        imm(3,32);udiv(4,25,3);msub(5,4,3,25);imm(6,8);madd(4,4,6,19);ld(4,4,16);imm(6,1);lslv(5,6,5);andReg(4,4,5);zeroCmp(4);cset(7,NE);imm(8,0);
        label("num_div_shift");cmp(8,27);bc(HS,"num_div_compare_start");imm(3,8);madd(9,8,3,24);ld(10,9,16);add(10,10,10);add(10,10,7);imm(11,1L<<32);udiv(7,10,11);imm(12,0xffffffffL);andReg(10,10,12);st(10,9,16);addi(8,8,1);branch("num_div_shift");
        label("num_div_compare_start");mov(8,27);
        label("num_div_compare");zeroCmp(8);bc(EQ,"num_div_sub_start");subi(8,8,1);imm(3,8);madd(9,8,3,24);ld(10,9,16);imm(11,0);cmp(8,22);bc(HS,"num_div_cmp_digit");madd(9,8,3,20);ld(11,9,16);
        label("num_div_cmp_digit");cmp(10,11);bc(HI,"num_div_sub_start");bc(LO,"num_div_bit");branch("num_div_compare");
        label("num_div_sub_start");imm(8,0);imm(7,0);
        label("num_div_sub");cmp(8,27);bc(HS,"num_div_set_bit");imm(3,8);madd(9,8,3,24);ld(10,9,16);imm(11,0);cmp(8,22);bc(HS,"num_div_sub_digit");madd(12,8,3,20);ld(11,12,16);
        label("num_div_sub_digit");sub(10,10,11);sub(10,10,7);zeroCmp(10);cset(7,MI);bc(GE,"num_div_sub_store");imm(11,1L<<32);add(10,10,11);label("num_div_sub_store");st(10,9,16);addi(8,8,1);branch("num_div_sub");
        label("num_div_set_bit");imm(3,1);cmp(26,3);bc(EQ,"num_div_bit");imm(3,32);udiv(4,25,3);msub(5,4,3,25);imm(6,1);lslv(5,6,5);imm(6,8);madd(4,4,6,23);ld(7,4,16);orReg(7,7,5);st(7,4,16);branch("num_div_bit");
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
        label("num_addsub");smallAdd();ifRat(0,"rat_binary");ifRat(1,"rat_binary");branch("int_addsub");
        label("num_mul");smallMultiply();ifRat(0,"rat_multiply");ifRat(1,"rat_multiply");branch("int_mul");label("rat_multiply");imm(2,2);branch("rat_binary");
        label("num_divrem");zeroCmp(2);bc(NE,"num_mod_only");ifRat(0,"rat_divide");ifRat(1,"rat_divide");
        imm(3,1);cmp(0,3);bc(EQ,"trap");andReg(4,0,3);andReg(5,1,3);andReg(4,4,5);zeroCmp(4);bc(EQ,"rat_integer_div");
        asr1(3,1);asr1(4,0);emit(0x9ac00c00|(4<<16)|(3<<5)|5);msub(6,5,4,3);zeroCmp(6);bc(NE,"rat_integer_div");mov(0,5);branch("num_encode");
        label("rat_integer_div");mov(3,0);mov(0,1);mov(1,3);branch("rat_make");
        label("num_mod_only");smallRem();ifRat(0,"trap");ifRat(1,"trap");branch("int_divrem");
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

        label("num_compare");compactPair("compare_fallback");cmp(1,0);cset(3,GT);cset(4,LT);sub(0,3,4);emit(0xd65f03c0);
        label("compare_fallback");ifRat(0,"rat_compare");ifRat(1,"rat_compare");branch("int_compare");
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
        if(nativeObject!=null){
            label("cap_i64");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"signed_box");
            asr1(0,0);emit(0xd65f03c0);
            label("signed_box");ld(4,0,0);ld(1,0,8);imm(2,2);cmp(1,2);bc(NE,"region_trap");
            ld(1,0,16);ld(2,0,24);imm(3,1L<<32);madd(0,2,3,1);
            imm(1,1);cmp(4,1);bc(NE,"signed_minus");zeroCmp(0);bc(MI,"region_trap");emit(0xd65f03c0);
            label("signed_minus");imm(1,-1);cmp(4,1);bc(NE,"region_trap");
            imm(1,Long.MIN_VALUE);cmp(0,1);bc(HI,"region_trap");sub(0,31,0);emit(0xd65f03c0);
        }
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
            label(entry.getValue());saveBig();mov(24,1);mov(19,0);ld(20,19,0);mov(0,20);call("alloc_array");mov(21,0);imm(22,0);imm(23,0);
            label(loop);cmp(22,20);bc(HS,done);imm(3,8);madd(4,22,3,19);ld(0,4,8);
            List<Ty> all=arguments(key.fn,List.of(key.element),null);
            for(int i=1;i<all.size();i++){ld(9,24,8*i);push(9);}
            push(0);mov(15,24);int cleanup=prepareCall(all.size());
            dispatchFunction(key.fn,all,null);finishCall(cleanup);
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
        label("putc");if(user){emit(0xd4000021);emit(0xd65f03c0);}imm(9,Arm64.UART);a.load32(10,9,0x18);emit(0x37000000|(5<<19)|((-1&0x3fff)<<5)|10);a.store32(0,9,0);emit(0xd65f03c0);
        // Signed decimal formatting, unsigned absolute magnitude; handles Long.MIN_VALUE.
        label("printnum");imm(1,1);andReg(2,0,1);zeroCmp(2);bc(EQ,"print_big_num");emit(0x9341fc00);label("print_raw");mov(15,30);mov(4,0);String nonneg=fresh("nonnegative"),digit=fresh("digit"),output=fresh("digitout"),next=fresh("nextdigit"),done=fresh("numdone");zeroCmp(4);bc(GE,nonneg);emit(0xcb0403e4);imm(0,'-');call("putc");label(nonneg);imm(5,1_000_000_000_000_000_000L);imm(7,0);imm(8,10);label(digit);emit(0x9ac50886);emit(0x9b0590c4);zeroCmp(6);bc(NE,output);zeroCmp(7);bc(NE,output);imm(0,1);cmp(5,0);bc(NE,next);label(output);addi(0,6,'0');call("putc");imm(7,1);label(next);emit(0x9ac808a5);zeroCmp(5);bc(EQ,done);branch(digit);label(done);mov(30,15);emit(0xd65f03c0);
        exceptionRuntime();arrayRuntime();stringRuntime();objectRuntime();mapRuntime();typedArrayRuntime();typedMapRuntime();numberRuntime();memoryRuntime();hardwareRuntime();coreRuntime();arrayLibraryRuntime();textLibraryRuntime();ioRuntime();if(mmuEnabled)mmuRuntime();if(timer())new TimerIRQ(this).emit();if(tasks!=null)tasks.emit(this);
        label("trap");text("Virel trap: integer, division or stack safety violation\r\n");branch("halt");label("halt");if(user)emit(0xd4000001);emit(0xd503205f);branch("halt");
    }
    void mmuVectors(){
        branch("mmu_boot");
        while((a.code.size()*4)%2048!=0)emit(0xd503201f);
        label("mmu_vectors");for(int i=0;i<16;i++){branch(tasks!=null&&i==8?"lower_sync":tasks!=null&&i==9?"lower_irq":timer()&&i==5?"irq_entry":"mmu_fault");for(int j=1;j<32;j++)emit(0xd503201f);}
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
        imm(9,PT_ROOT);imm(10,tasks!=null?PT_ROOT+0x41000:PT_STACK+(timer()?8192:4096));
        label("mmu_clear");cmp(9,10);bc(HS,"mmu_tables");st(31,9,0);addi(9,9,8);branch("mmu_clear");
        label("mmu_tables");
        tableEntry(PT_ROOT,0,PT_LOW|3);tableEntry(PT_ROOT,1,PT_RAM|3);
        tableEntry(PT_LOW,(int)(Arm64.UART>>21),PT_UART|3);
        long nx=(1L<<53)|(1L<<54),normal=0x704L,rx=normal|0x80L|(1L<<54)|1,rw=normal|nx|1;
        if(tasks!=null)tasks.map(this,nx);if(timer())new TimerIRQ(this).map(PT_STACK+4096,nx);
        tableEntry(PT_UART,(int)((Arm64.UART>>12)&511),Arm64.UART|nx|0x403);
        for(int i=0;i<5;i++)tableEntry(PT_RAM,i,0x40000000L+0x200000L*i|rx);
        tableEntry(PT_RAM,7,PT_STACK|3);
        imm(9,PT_STACK+256*8);imm(10,STACK_BOTTOM|rw|2);imm(11,PT_STACK+4096);imm(12,4096);
        label("mmu_stack_pages");cmp(9,11);bc(HS,"mmu_stack_done");st(10,9,0);addi(9,9,8);add(10,10,12);branch("mmu_stack_pages");label("mmu_stack_done");
        for(int i=16;i<25;i++)tableEntry(PT_RAM,i,0x40000000L+0x200000L*i|rw);
        for(int i=32;i<36;i++)tableEntry(PT_RAM,i,0x40000000L+0x200000L*i|rw);
        tableEntry(PT_RAM,40,PT_ROOT|rw);
        label("install_tables");imm(0,0xff04);emit(0xd518a200); // MAIR_EL1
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
        byte[] kernel=optimizedImage(program);
        return tasks==null?kernel:tasks.pack(kernel);
    }
    byte[] optimizedImage(Node program){
        byte[] checked=emitImage(program);
        if(optLevel!=3 || optBudget==0)return checked;
        ScalarPass pass=new ScalarPass(this);
        EscapePass escape=new EscapePass(this);
        Node optimized=pass.optimize(escape.optimize(program));
        InlinePass inline=new InlinePass(this);
        optimized=inline.optimize(optimized);
        FlowIR ir=new FlowIR(this);
        optimized=ir.optimize(optimized);
        optimized=new LlvmPass(this).optimize(optimized);
        if(optimized==program)return checked;
        RuntimeArm64 next=new RuntimeArm64(heapEnd-HEAP_START,hardware,2,optBudget,user,worker);next.tasks=tasks;
        next.neon=neon;next.nativeObject=nativeObject;next.mmuEnabled=mmuEnabled;
        next.mmuProbe=mmuProbe;
        byte[] candidate;
        try{candidate=next.emitImage(optimized);}
        catch(Diagnostic unsupported){return checked;}
        optBudget=next.optBudget;
        if(candidate.length>=checked.length)return checked;
        System.out.println("Flow IR "+ir.stats()+", scalar objects="+escape.replaced+", inlined="+inline.count);
        System.out.println("O3 propagated="+pass.propagated+", eliminated="+pass.removed+", specialized="+pass.calls+", scalar fields="+pass.scalars);
        return candidate;
    }
    private byte[] emitImage(Node program){
        for(Node raw:program.children()){Node n=raw.tag().equals("visibility")?raw.children().get(0):raw;if(n.tag().equals("const")){if(consts.containsKey(n.value()))throw error(n,"duplicate constant");consts.put(n.value(),a.evaluate(n.children().get(0)));}else if(n.tag().equals("func")){List<Node> ps=n.children().subList(0,n.children().size()-1);if(ps.size()>64)throw error(n,"up to 64 arguments supported");Set<String> names=new HashSet<>();for(Node p:ps)if(!names.add(p.value()))throw error(p,"duplicate parameter");String key=n.value()+"/"+ps.size();if(functions.putIfAbsent(key,new Function(n,List.copyOf(ps),null,false))!=null)throw error(n,"duplicate function "+key);}}
        registerClasses(program);
        planReferences(program);
        for(Function f:functions.values())planReferences(f.node.children().getLast());
        for(Function f:functions.values())shapeCheck(f.node.children().get(f.node.children().size()-1));
        infer(program);
        if(mmuEnabled)mmuVectors();
        imm(16,HANDLER);mov(31,16);st(31,31,32);st(31,31,40);st(31,31,0);st(31,31,8);st(31,31,16);st(31,31,24);imm(28,HEAP_START);imm(3,bitmapEnd);st(31,3,0);if(!user&&!worker)VirtBoard.console(a);
        if(timer()&&!mmuEnabled)throw error(program,"timer requires --mmu on");
        if(mmuEnabled){call("mmu_enable");if(neon)new NeonLoop(this).enable();mmuProbe();if(timer())call("irq_init");}
        reset(null);prologue();for(Node raw:program.children()){Node n=raw.tag().equals("visibility")?raw.children().get(0):raw;if(!Set.of("func","const","class").contains(n.tag()))statement(n);}finishFrame();branch("halt");for(Unit u:units.values())function(u);runtime();if(nativeObject!=null)nativeObject.emit(this);resolve();if(a.code.size()*4L>0x800000)throw new IllegalStateException("program overlaps reserved stack");ByteBuffer b=ByteBuffer.allocate(a.code.size()*4).order(ByteOrder.LITTLE_ENDIAN);a.code.forEach(b::putInt);return b.array();
    }
}
