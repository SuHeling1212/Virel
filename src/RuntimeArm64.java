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
    final boolean elasticHeap,kernelHeap;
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
        this(bytes,hardware,optLevel,optBudget,user,worker,false);
    }
    RuntimeArm64(long bytes,Set<String> hardware,int optLevel,long optBudget,boolean user,boolean worker,boolean kernelHeap){
        this.user=user;this.worker=worker;this.kernelHeap=kernelHeap;
        if(kernelHeap&&(user||worker))throw new IllegalArgumentException("kernel heap requires EL1");
        STACK_TOP=worker?0x43400000L:user?0x80600000L:0x41000000L;STACK_BOTTOM=STACK_TOP-0x100000;
        HANDLER=STACK_TOP-48;LINE_CR_PENDING=STACK_TOP-8;
        // Embedded UserContext images keep their original fixed 2 MiB ABI.
        elasticHeap=kernelHeap||(user&&bytes>(1<<21));
        HEAP_START=kernelHeap?0x7fc0000000L:elasticHeap?0xc0000000L:(worker||user?STACK_TOP:0x42000000L);
        HEAP_END=kernelHeap?0x8000000000L:elasticHeap?0x100000000L:worker?0x43600000L:user?0x80800000L:0x43000000L;
        BITMAP_START=kernelHeap?0x7f80000000L:elasticHeap?0x100000000L:HEAP_END;MARK_START=kernelHeap?0x7f82000000L:elasticHeap?0x102000000L:worker?0x43800000L:user?0x80a00000L:0x44000000L;MARK_END=MARK_START+(elasticHeap?0x20000000L:0x800000);
        this.hardware=Set.copyOf(hardware);this.optLevel=optBudget==0?0:optLevel;this.optBudget=optBudget;
        if(bytes<1024||bytes>HEAP_END-HEAP_START||bytes%8!=0)throw new IllegalArgumentException("heap budget must be 1024.."+(HEAP_END-HEAP_START)+" bytes, divisible by 8");
        heapEnd=HEAP_START+bytes;// The control words must remain physically accessible before boardInit enables MMU.
        bitmapEnd=kernelHeap?0x43080000L:BITMAP_START+((bytes+511)/512)*8;
    }
    static final int MAX_FRAME=32752, EQ=0, NE=1, HS=2, LO=3, MI=4, VS=6, HI=8, LS=9, GE=10, LT=11, GT=12, LE=13;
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
    record Method(String name,String key,Function function,boolean exported,boolean explicitPublic){}
    enum Access { READ, WRITE, OWNER }
    final Map<Ty,Access> access=new IdentityHashMap<>();
    final Map<Klass,Ty> reads=new IdentityHashMap<>(),writes=new IdentityHashMap<>();
    Access accessOf(Ty t){return access.getOrDefault(t,Access.OWNER);}
    Ty restrict(Ty t,Access limit,Node n){
        if(limit==Access.OWNER)return t;
        if(t.klass!=null){
            if(accessOf(t).ordinal()<=limit.ordinal())return t;
            return (limit==Access.READ?reads:writes).computeIfAbsent(t.klass,k->{
                Ty view=new Ty(limit+"("+k.name+")",k);
                access.put(view,limit);return view;
            });
        }
        if(t.element!=null)return arrayOf(restrict(t.element,limit,n),n);
        if(t.mapValue!=null)return mapOf(restrict(t.mapValue,limit,n),n);
        if(capability(t)||t.functionKey!=null)throw error(n,"cannot expose unrestricted capability through object view");
        return t;
    }
    Ty view(Ty t,Node n){
        if(n.children().size()!=1)throw error(n,"object view takes no arguments");
        if(n.value().equals("writable")&&accessOf(t)==Access.READ)throw error(n,"cannot upgrade read-only view");
        return restrict(t,n.value().equals("readOnly")?Access.READ:Access.WRITE,n);
    }
    Klass mutable(Ty t,Node n){
        if(accessOf(t)==Access.READ)throw error(n,"read-only field mutation");
        return klass(t,n);
    }
    void checkAccess(Ty t,Method m,Node n){
        if(accessOf(t)==Access.READ&&!m.explicitPublic)throw error(n,"write access required for "+n.value());
    }
    static final class Klass {
        final String key,name,printLabel,printBody;final Ty type;final Node node;final int id;Klass base;
        final Map<String,Field> fields=new LinkedHashMap<>();
        final Map<String,Method> methods=new LinkedHashMap<>();
        Klass(Node n,String label,int id){node=n;key=n.value();name=key.substring(key.lastIndexOf('$')+1);printLabel=label;printBody=label+"_body";this.id=id;type=new Ty("OBJECT("+name+")",this);}
    }
    final Map<String,Klass> classes=new LinkedHashMap<>();Klass currentClass;

    boolean needsCaseTables;
    final Map<Ty,String> arrayFindLabels=new LinkedHashMap<>();
    record CallbackKey(Ty fn,Ty element,boolean filter){}
    final Map<CallbackKey,String> callbackLabels=new LinkedHashMap<>();
    boolean callbackBuiltin(String name){return name.equals("array.map")||name.equals("array.filter");}
    Ty callbackResult(String name,Ty source,Ty result,Node n){if(result==Ty.UNKNOWN)return Ty.UNKNOWN;if(name.equals("array.filter")){require(result,Ty.BOOL,n);return source;}requireValue(result,n);return arrayOf(result,n);}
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
        reloadHomes();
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
    void exceptionRuntime(){LibObjects.exceptionRuntime(this);}
    final Arm64 a=new Arm64(); final Map<String,Integer> labels=new LinkedHashMap<>(); final List<Fix> fixes=new ArrayList<>();
    final Map<String,Function> functions=new LinkedHashMap<>(); final Map<String,Object> consts=a.constants;
    final ArrayDeque<Loop> loops=new ArrayDeque<>();
    Map<String,Integer> slots;Map<String,Ty> types; Set<String> assigned; String returnLabel; int serial;
    String fresh(String p){return p+"_"+serial++;}
    void emit(int v){a.emit(v);} void imm(int d,long v){a.imm(d,v);}
    void label(String l){if(labels.putIfAbsent(l,a.code.size())!=null)throw new IllegalStateException("duplicate label "+l);}
    final Map<Integer,Integer> sharedHomes=new LinkedHashMap<>();
    void branch(String l){fix(l,26,0x14000000);} void call(String l){
        // Several disjoint intervals can share a color. Save the physical
        // value before a clobber without moving outgoing stack arguments.
        boolean restore=!registers.isEmpty()&&!preservesHomes(l);
        if(restore)sharedHomes.forEach((reg,offset)->st(reg,29,offset));
        fix(l,26,0x94000000);
        if(restore)reloadHomes();
    }
    boolean preservesHomes(String label){
        return label.startsWith("num_")||label.equals("alloc_array")||label.equals("alloc_leaf_full")
            ||label.equals("alloc_instance")||label.equals("alloc_closure")||label.equals("array_get")||label.equals("array_set")
            ||label.equals("install_handler");
    }
    void reloadHomes(){
        sharedHomes.forEach((reg,offset)->ld(reg,29,offset));
        for(var e:registers.entrySet())if(!sharedHomes.containsKey(e.getValue())&&assigned.contains(e.getKey()))
            ld(e.getValue(),29,slots.get(e.getKey()));
    }
     void bc(int c,String l){
        // A linked kernel can span more than the signed imm19 range.
        // Emit the inverse test over B (imm26) before assigning any labels,
        // preserving native relocations, stack maps and frame fixups.
        if(!user && nativeObject!=null){
            if(c<0 || c>=14)throw new IllegalArgumentException("non-invertible condition");
            emit(0x54000000 | (2<<5) | (c^1));
            branch(l);
        }else fix(l,19,0x54000000|c);
    }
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
    // The collector visits both words. Never let the alignment word retain
    // a previous allocation snapshot. STP Xt,XZR,[SP] writes both together.
    void push(int r){subi(31,31,16);checkStack();emit(0xa9007fe0|r);} void pop(int r){ld(r,31,0);addi(31,31,16);}
    int framePatch,frameBytes;
    // ARM64 unsigned scaled LDR/STR offsets cover 0..32760 bytes.
    // Stack adjustment uses both immediate forms, not a fixed slot count.
    void addFrameOffset(int d,int n,int size) {
        addi(d,n,size&4095);
        if(size>=4096)emit(0x91400000|((size>>>12)<<10)|(d<<5)|d);
    }
    int reserveFrameWord(Node at) {
        if(frameBytes+8>MAX_FRAME)throw error(at,"ARM64 frame exceeds addressable stack offsets");
        int next=frameBytes;frameBytes+=8;return next;
    }
    record FrameMap(int size,BitSet roots,BitSet clear,boolean entry){}
    final List<FrameMap> frames=new ArrayList<>();
    int savedEnd;
    void frameMap(int size){
        BitSet roots=new BitSet(),clear=new BitSet();
        for(int i=8;i<savedEnd;i+=8)roots.set(i/8);
        for(var e:slots.entrySet()){
            if(types.get(e.getKey())==Ty.BOOL)continue;
            int i=e.getValue()/8;
            roots.set(i);
            if(!parameters.contains(e.getKey()))clear.set(i);
        }
        if(!clear.isEmpty()){
            int id=frames.size();
            int at=labels.get("frame_body_"+id)-2;
            a.code.set(at,0x14000000);
            fixes.add(new Fix(at,"frame_init_"+id,26));
        }
        frames.add(new FrameMap(size,roots,clear,frames.isEmpty()));
    }
    final Map<String,Integer> uniqueSlots=new HashMap<>();
    final Map<Integer,Integer> incoming=new HashMap<>();
    Set<String> parameters=Set.of();
    void prologue(){
        frameBytes=savedEnd=8;incoming.clear();uniqueSlots.clear();
        subi(31,31,16);checkStack();a.saveFramePair();
        framePatch=a.code.size();subi(31,31,0);subi(31,31,0);checkStack();mov(29,31);
        imm(16,frames.size());st(16,29,0);label("frame_body_"+frames.size());
    }
    int finishFrame(){
        int size=(frameBytes+15)&~15;
        if(size>MAX_FRAME||incoming.values().stream().anyMatch(arg->size/8+2+arg>4095))
            throw new Diagnostic(1,1,"ARM64 frame or incoming stack argument exceeds addressable offsets");
        frameMap(size);
        a.code.set(framePatch,a.code.get(framePatch)|((size&4095)<<10));
        if(size>=4096)a.code.set(framePatch+1,a.code.get(framePatch+1)|0x00400000|((size>>>12)<<10));
        incoming.forEach((pos,arg)->a.code.set(pos,a.code.get(pos)|((size/8+2+arg)<<10)));
        return size;
    }
    void epilogue(){addFrameOffset(31,29,finishFrame());a.restoreFramePair();emit(0xd65f03c0);}
    Diagnostic error(Node n,String msg){return new Diagnostic(n.at(),msg);}
    boolean subtype(Klass child,Klass parent){for(Klass k=child;k!=null;k=k.base)if(k==parent)return true;return false;}
    boolean assignable(Ty got,Ty expected){return got==expected||(got.functionKey!=null&&expected.functionKey!=null&&!captures.containsKey(got)&&!captures.containsKey(expected)&&targets(expected).containsAll(targets(got)))||(got==Ty.NULL&&expected.klass!=null)||(got.klass!=null&&expected.klass!=null&&accessOf(got)==accessOf(expected)&&subtype(got.klass,expected.klass));}
    void require(Ty got,Ty expected,Node n){if(!assignable(got,expected))throw error(n,"expected "+expected+", found "+got);}
    void requireValue(Ty t,Node n){if(t==Ty.VOID||t==Ty.UNKNOWN)throw error(n,"expression does not produce a resolved value");}
    int slot(String name,Node n){Integer old=slots.get(name);if(old!=null)return old;int next=reserveFrameWord(n);slots.put(name,next);return next;}
    void reset(String ret){expectedReturn=null;currentClass=null;slots=new LinkedHashMap<>();types=new LinkedHashMap<>();assigned=new LinkedHashSet<>();returnLabel=ret;loops.clear();}
    Map<Node,DynamicSum> dynamicSums=Map.of();
    Map<String,Integer> registers=Map.of();
    void mirror(String name,int src){
        Integer reg=registers.get(name);
        if(reg!=null)mov(reg,src);
    }
    void readLocal(int reg,String name){if(registers.containsKey(name))mov(reg,registers.get(name));else ld(reg,29,slots.get(name));}
    void bind(String name,Ty t,Node n){if(name.equals("this"))throw error(n,"cannot rebind this");requireValue(t,n);if(consts.containsKey(name))throw error(n,"cannot assign to constant "+name);Ty prev=types.putIfAbsent(name,t);if(prev!=null&&!assignable(t,prev))throw error(n,"inconsistent type for "+name);st(0,29,slot(name,n));initOwnership(name,t,n);mirror(name,0);assigned.add(name);}
    // A fresh private array can be updated until a value read may publish
    // it. Keep the witness in the frame so paths, exceptions and loops agree.
    void initOwnership(String name,Ty t,Node at){
        if(optLevel>=2&&(t.element!=null||t.mapValue!=null||t==Ty.STRING)){
            if(!uniqueSlots.containsKey(name)){uniqueSlots.put(name,reserveFrameWord(at));}
            st(31,29,uniqueSlots.get(name));
        }
    }
    // AST leaves survive SSA rewriting. An overloaded + may enter LLVM
    // only when every observed specialization agrees on its numeric inputs.
    final Map<Node,Boolean> numericLeaves=new IdentityHashMap<>();
    Ty load(String name,Node n){
        if(optLevel==3&&n.tag().equals("name"))
            numericLeaves.merge(n,types.get(name)==Ty.INT,Boolean::logicalAnd);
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
        imm(0,limbs+1L);call("alloc_leaf_full");imm(1,x.signum());st(1,0,0);imm(1,limbs);st(1,0,8);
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
        if(!m.exported&&(caller!=m.function.owner||!n.children().getFirst().tag().equals("name")||!n.children().getFirst().value().equals("this")))throw error(n,"private method "+m.function.owner.name+"."+name);return m;
    }
    void alive(int reg){zeroCmp(reg);bc(EQ,"null_trap");ld(17,reg,0);zeroCmp(17);bc(EQ,"object_trap");}
    Klass superBase(Klass caller,Node n){if(caller==null||caller.base==null)throw error(n,"super requires a derived class method");return caller.base;}
    Klass fieldClass(Node n,Klass receiver,Klass caller){return n.tag().equals("supermember")?superBase(caller,n):receiver;}
    Ty member(Node n){Ty recv=expr(n.children().get(0));Klass k=klass(recv,n);Field f=field(fieldClass(n,k,currentClass),n.value(),currentClass,n);alive(0);ld(0,0,f.offset);return restrict(f.type,accessOf(recv),n);}
    void fieldAssign(Node n,Node l,Node r){
        Klass k=mutable(expr(l.children().get(0)),l);Field f=field(fieldClass(l,k,currentClass),l.value(),currentClass,l);alive(0);push(0);Ty t;
        if(n.value().equals("="))t=expr(r);
        else{ld(0,0,f.offset);push(0);Ty rhs=expr(r);pop(1);t=bop(n.value().substring(0,1),f.type,rhs,n);}
        require(t,f.type,n);pop(1);alive(1);st(0,1,f.offset);
    }
    Ty fieldIncrement(Node n,Node l){
        Klass k=mutable(expr(l.children().get(0)),l);Field f=field(fieldClass(l,k,currentClass),l.value(),currentClass,l);require(f.type,Ty.INT,n);alive(0);push(0);ld(0,0,f.offset);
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
        imm(0,k.fields.size()+1);call("alloc_instance");imm(1,1);st(1,0,0);imm(1,k.id);st(1,0,8);push(0);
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
    // User-defined methods keep precedence. Dispatch on the live instance's class.
    static final Set<String> REFLECTION = Set.of("reflectFields","reflectTypes","reflectMethods","reflectGet","reflectSet");
    boolean reflection(Klass k,Node n){
        return REFLECTION.contains(n.value()) && !k.methods.containsKey(n.value()+"/"+(n.children().size()-1));
    }
    Ty reflectionType(Node n,List<Ty> args){
        boolean write=n.value().equals("reflectSet");
        boolean lookup=write||n.value().equals("reflectGet");
        if(args.size()!=(lookup?3:1))throw error(n,"wrong reflection argument count");
        if(!lookup)return arrayOf(Ty.STRING,n);
        if(write)mutable(args.getFirst(),n);
        checkKnown(args.get(1),Ty.STRING,n);
        Ty t=args.get(2);
        if(t==Ty.UNKNOWN)return Ty.UNKNOWN;
        if(!write&&(t.klass!=null||t.element!=null||t.mapValue!=null))
            return restrict(t,accessOf(args.getFirst()),n);
        if(t!=Ty.INT&&t!=Ty.STRING&&t!=Ty.BOOL)throw error(n,"reflection requires a scalar value");
        return write?Ty.BOOL:t;
    }
    Ty reflect(Node n,Ty receiver,Klass base){
        List<Ty> args=new ArrayList<>(List.of(receiver));
        alive(0);
        push(0);
        for(int i=1;i<n.children().size();i++){
            args.add(expr(n.children().get(i)));
            push(0);
        }
        Ty result=reflectionType(n,args);
        int bytes=args.size()*16;
        ld(9,31,bytes-16);
        alive(9); // Argument evaluation may have destroyed the receiver.
        String done=fresh("reflection_done");
        for(Klass k:descendants(base)){
            String next=fresh("reflection_class");
            ld(10,9,8);imm(11,k.id);cmp(10,11);bc(NE,next);
            if(args.size()==1)reflectNames(n,k,receiver);
            else reflectScalar(n,k,args.get(2));
            branch(done);
            label(next);
        }
        branch("object_trap");
        label(done);
        addi(31,31,bytes);
        return result;
    }
    void reflectNames(Node n,Klass k,Ty receiver){
        List<String> names=new ArrayList<>();
        if(!n.value().equals("reflectMethods")){
            boolean types=n.value().equals("reflectTypes");
            for(Field f:k.fields.values())if(f.exported)names.add(types?declaredTypeName(f.type):f.name);
        }else{
            for(var entry:k.methods.entrySet()){
                Method m=entry.getValue();
                if(m.exported&&!m.name.equals("init")&&(m.explicitPublic||accessOf(receiver)!=Access.READ))
                    names.add(entry.getKey());
            }
        }
        imm(0,names.size());call("alloc_array");push(0);
        for(int i=0;i<names.size();i++){
            stringLiteral(names.get(i),n);
            ld(1,31,0);imm(2,i);imm(3,8);madd(1,2,3,1);st(0,1,8);
        }
        pop(0);
    }
    void reflectScalar(Node n,Klass k,Ty type){
        boolean write=n.value().equals("reflectSet");
        String done=fresh("field_done");
        // Stack holds value/default, field name and receiver, in that order.
        for(Field f:k.fields.values()){
            if(!f.exported||f.type!=type)continue;
            String next=fresh("field_next");
            stringLiteral(f.name,n);ld(1,31,16);call("array_equal");
            zeroCmp(0);bc(EQ,next);
            ld(9,31,32);
            if(write){ld(10,31,0);st(10,9,f.offset);imm(0,1);}
            else ld(0,9,f.offset);
            branch(done);
            label(next);
        }
        if(write)imm(0,0);
        else ld(0,31,0);
        label(done);
    }
    Ty invokeMethod(Node n){
        int count=n.children().size()-1;Ty receiver=expr(n.children().get(0));if(capability(receiver))return capMethod(n,receiver);Klass k=klass(receiver,n);
        if(reflection(k,n))return reflect(n,receiver,k);
        if(Set.of("readOnly","writable").contains(n.value()))return view(receiver,n);
            if(n.value().equals("destroy")&&accessOf(receiver)!=Access.OWNER)throw error(n,"owner required for destroy");
        if(Set.of("destroy","exists","type").contains(n.value())){
            if(count!=0)throw error(n,"object lifecycle method takes no arguments");
            switch(n.value()){
                case "destroy"->{zeroCmp(0);bc(EQ,"null_trap");imm(1,0);st(1,0,0);return Ty.VOID;}
                case "exists"->{String done=fresh("exists_done");zeroCmp(0);bc(EQ,done);ld(0,0,0);zeroCmp(0);cset(0,NE);label(done);return Ty.BOOL;}
                default->{dispatchType(k,n);return Ty.STRING;}
            }
        }
        if(n.value().equals("init"))throw error(n,"constructor can only be invoked by new");
        Method m=method(k,n.value(),count,currentClass,n);checkAccess(receiver,m,n);alive(0);push(0);
        List<Ty> args=new ArrayList<>();args.add(k.type);
        for(int i=1;i<n.children().size();i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
        int cleanup=prepareCall(count+1);alive(0);
        Unit base=methodUnit(m,args,n);
        if(!m.exported){call(base.label);finishCall(cleanup);return restrict(base.result,accessOf(receiver),n);}
        // Closed-world dispatch uses the actual class tag.
        List<Klass> candidates=descendants(k);List<Unit> targets=new ArrayList<>();List<String> cases=new ArrayList<>();
        for(Klass c:candidates){Unit u=methodUnit(method(c,n.value(),count,currentClass,n),args,n);if(!assignable(u.result,base.result))throw error(n,"incompatible override return type");targets.add(u);cases.add(fresh("dispatch_case"));}
        String done=fresh("dispatch_end");ld(16,0,8);
        for(int i=0;i<cases.size();i++){imm(17,candidates.get(i).id);cmp(16,17);bc(EQ,cases.get(i));}
        branch("object_trap");
        for(int i=0;i<cases.size();i++){label(cases.get(i));call(targets.get(i).label);branch(done);}label(done);finishCall(cleanup);return restrict(base.result,accessOf(receiver),n);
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
        if(name.equals("CPU.request")||name.equals("CPU.invoke")){
            if(!user||count!=1)throw error(n,"CPU.request requires one EL0 argument");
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
        if(Set.of("CPU.create","CPU.resume","CPU.release","CPU.reply").contains(name)){
            int expected=name.equals("CPU.create")?0:(name.equals("CPU.resume")||name.equals("CPU.reply"))?2:1;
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
        if(name.equals("CPU.request")||name.equals("CPU.invoke")){checkKnown(args.getFirst(),Ty.INT,n);return name.equals("CPU.invoke")?Ty.INT:Ty.VOID;}
        if(name.startsWith("CPU.map")||name.startsWith("CPU.unmap")||name.equals("CPU.yield"))return Ty.VOID;
        if(name.equals("CPU.reply")||name.equals("CPU.release")||name.equals("CPU.resume")){
            for(Ty t:args)checkKnown(t,Ty.INT,n);
            return name.equals("CPU.resume")?Ty.INT:Ty.BOOL;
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
            case "CPU.invoke"->{call("cap_u64");emit(0xd4000081);call("cap_uencode");}
            case "CPU.request"->{call("cap_u64");emit(0xd4000061);} // SVC #3
            case "CPU.yield"->emit(0xd4000041);
            case "CPU.value"->{imm(1,UserContext.VALUE);ld(0,1,0);call("cap_uencode");}
            case "Pages.allocate","Pages.free","Pages.map","Pages.unmap"->Pages.emit(this,name);
            case "CPU.create","CPU.resume","CPU.release","CPU.reply"->tasks.dispatch(this,name);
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
    void registerMethod(Klass k,Node n,boolean pub,boolean explicit,Set<String> own){
        n=constructorBody(k,n);
        if(k.base==null&&(countTag(n,"supermethod")>0||countTag(n,"supermember")>0))throw error(n,"super requires a derived class");
        if(Set.of("destroy","exists","type","readOnly","writable").contains(n.value()))throw error(n,"reserved lifecycle method "+n.value());
        List<Node> ps=new ArrayList<>();ps.add(new Node("parameter","this",n.at(),List.of()));ps.addAll(n.children().subList(0,n.children().size()-1));
        if(ps.size()>64)throw error(n,"method supports at most 63 explicit arguments");
        Set<String> names=new HashSet<>();for(Node p:ps)if(!names.add(p.value()))throw error(p,"duplicate method parameter");
        String local=n.value()+"/"+(ps.size()-1),key=k.key+"#"+local;
        if(!own.add(local))throw error(n,"duplicate method "+local);
        Method inherited=k.methods.get(local);
        if(inherited!=null&&(!inherited.exported||!pub||(inherited.explicitPublic&&!explicit)))throw error(n,"cannot override private method or reduce visibility: "+local);
        Function f=new Function(n,List.copyOf(ps),k,n.value().equals("init"));k.methods.put(local,new Method(n.value(),key,f,pub,explicit));functions.put(key,f);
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
            }else if(n.tag().equals("func"))registerMethod(k,n,pub,raw.tag().equals("visibility")&&pub,own);
        }
        if(k.base!=null&&own.stream().noneMatch(x->x.startsWith("init/"))){
            Node n=new Node("func","init",k.node.at(),List.of(new Node("block","",k.node.at(),List.of())));registerMethod(k,n,true,false,own);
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
        int[] cps=str.codePoints().toArray();imm(0,cps.length);call("alloc_leaf_full");
        for(int i=0;i<cps.length;i++){
            int cp=cps[i];if(cp>=0xd800&&cp<=0xdfff)throw error(n,"invalid Unicode scalar");
            imm(1,cp);
            if(i<4095)st(1,0,8*(i+1));
            else{imm(2,i);imm(3,8);madd(2,2,3,0);st(1,2,8);}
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
            if(k!=null&&k<4095){
                imm(1,k);ld(2,0,0);cmp(1,2);bc(HS,"memory_trap");
                ld(0,0,(k.intValue()+1)*8);return element;
            }
            int delta=0;
            if(subscript.tag().equals("binary")&&Set.of("+","-").contains(subscript.value())){
                Long offset=compactLiteral(subscript.children().getLast());
                if(offset!=null&&offset<=4095){
                    delta=offset.intValue()*(subscript.value().equals("+")?1:-1);
                    subscript=subscript.children().getFirst();
                }
            }
            if(subscript.tag().equals("name")&&assigned.contains(subscript.value())
                &&!consts.containsKey(subscript.value())&&types.get(subscript.value())==Ty.INT){
                readLocal(1,subscript.value());
                // A small integral shift cannot turn a nonintegral rational or
                // a boxed large integer into an addressable array index.
                testLowBit(1);bc(EQ,"memory_trap");asr1(1,1);
                if(delta>0)addi(1,1,delta);
                if(delta<0)subi(1,1,-delta);
                ld(2,0,0);cmp(1,2);bc(HS,"memory_trap");
                imm(2,8);madd(0,1,2,0);ld(0,0,8);return element;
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
            Klass k=mutable(expr(root.children().get(0)),root);f=field(fieldClass(root,k,currentClass),root.value(),currentClass,root);alive(0);push(0);ld(0,0,f.offset);initial=f.type;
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
            if(optLevel>=2&&optStep())call(op.equals("++")?"num_inc":"num_dec");
            else{mov(1,0);numberLiteral(1);bop(op.equals("++")?"+":"-",Ty.INT,Ty.INT,n);}
            bind(x.value(),Ty.INT,x);if(n.tag().equals("postfix"))pop(0);return Ty.INT;
        }
        if(op.equals("-")&&x.tag().equals("number"))return value(a.negate(a.evaluate(x),n),n);
        // A length query never publishes an alias or upgrades shared storage.
        Ty t=op.equals("#")&&x.tag().equals("name")&&uniqueSlots.containsKey(x.value())
            ?borrow(x.value(),x):expr(x);
        if(op.equals("#")){if(t.element==null&&t.mapValue==null&&t!=Ty.STRING)throw error(n,"length requires collection or string");ld(0,0,0);if(t.mapValue!=null){imm(1,2);udiv(0,0,1);}call("num_encode");return Ty.INT;}switch(op){case "+"->require(t,Ty.INT,n);case "-"->{require(t,Ty.INT,n);imm(1,1);imm(2,1);call("num_addsub");}case "~"->{require(t,Ty.INT,n);call("num_bit_not");}case "!","not"->{require(t,Ty.BOOL,n);zeroCmp(0);cset(0,EQ);return Ty.BOOL;}default->throw error(n,"unsupported unary operation: "+op);}return Ty.INT;
    }
    // Tagged small integers preserve signed order. Branch directly on the
    // flags for the hot loop edge, keeping exact comparison for boxed values.
    boolean cachedNumber(Node n){
        return n.tag().equals("name")&&assigned.contains(n.value())&&types.get(n.value())==Ty.INT
            &&!consts.containsKey(n.value())&&registers.containsKey(n.value());
    }
    // Direct control-flow comparisons. Only bypass expression materialization
    // if RHS is a compact number or an initialized numeric slot. Preserve
    // source order: the left expression may mutate that slot.
    void loopTest(Node n,String exit){
        if(optLevel>=2&&n.tag().equals("binary")&&n.value().equals("and")&&optStep()){
            loopTest(n.children().getFirst(),exit);
            loopTest(n.children().getLast(),exit);
            return;
        }
        int fail=switch(n.value()){
            case "<"->GE;case ">"->LE;case "<="->GT;case ">="->LT;
            case "=="->NE;case "!="->EQ;default->-1;
        };
        if(optLevel>=2&&n.tag().equals("binary")&&fail>=0&&optStep()){
            Node left=n.children().getFirst(),right=n.children().getLast();
            Long bound=compactLiteral(right);
            boolean local=right.tag().equals("name")&&assigned.contains(right.value())
                &&types.get(right.value())==Ty.INT&&!consts.containsKey(right.value());
            if(bound!=null||local){
                int lhs=1,rhs=0;
                if(cachedNumber(left))lhs=registers.get(left.value());
                else{require(expr(left),Ty.INT,n);mov(1,0);}
                if(bound!=null)numberLiteral(bound);
                else if(cachedNumber(right))rhs=registers.get(right.value());
                else readLocal(0,right.value());
                String slow=fresh("boxed"),body=fresh("body");
                if(bound==null){andReg(3,lhs,rhs);testLowBit(3);}
                else testLowBit(lhs);
                bc(EQ,slow);cmp(lhs,rhs);bc(fail,exit);branch(body);
                label(slow);
                if(lhs!=1)mov(1,lhs);
                if(rhs!=0)mov(0,rhs);
                call("num_compare");zeroCmp(0);bc(fail,exit);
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
            if(literal!=null&&literal==1&&(op.equals("+")||op.equals("-"))){
                call(op.equals("+")?"num_inc":"num_dec");return Ty.INT;
            }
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
        if(op.equals("==")||op.equals("!=")){requireValue(l,n);requireValue(r,n);if(l.klass!=null&&r.klass!=null&&(subtype(r.klass,l.klass)||subtype(l.klass,r.klass))){cmp(1,0);cset(0,op.equals("==")?EQ:NE);return Ty.BOOL;}if(l==Ty.NULL&&r.klass!=null){cmp(1,0);cset(0,op.equals("==")?EQ:NE);return Ty.BOOL;}if((l.functionKey==null||r.functionKey==null)&&(l.klass==null||r.klass==null||!assignable(l,r)))require(r,l,n);if(l==Ty.INT){call("num_equal");if(op.equals("!=")){zeroCmp(0);cset(0,EQ);}return Ty.BOOL;}if(l.element!=null||l.mapValue!=null||l==Ty.STRING){call(equalLabel(l));if(op.equals("!=")){zeroCmp(0);cset(0,EQ);}return Ty.BOOL;}cmp(1,0);cset(0,op.equals("==")?EQ:NE);return Ty.BOOL;}
        if(op.equals("+")&&(l==Ty.STRING||r==Ty.STRING)){
            if(r!=Ty.STRING){push(1);toStringValue(r,n);pop(1);}
            if(l!=Ty.STRING){push(0);mov(0,1);toStringValue(l,n);mov(1,0);pop(0);}
            call("string_concat");return Ty.STRING;
        }
        require(l,Ty.INT,n);require(r,Ty.INT,n);
        switch(op){
            case "+","-"->{
                if(optLevel>=2&&optStep())call(op.equals("+")?"num_plus":"num_minus");
                else{imm(2,op.equals("+")?0:1);call("num_addsub");}
                return Ty.INT;
            }
            case "*"->{call("num_mul");return Ty.INT;}
            case "/","%"->{imm(2,op.equals("/")?0:1);call("num_divrem");return Ty.INT;}
            case "**"->{call("num_pow");return Ty.INT;}
            case "&","|","^"->{imm(2,op.equals("&")?0:op.equals("|")?1:2);call("num_bitwise");return Ty.INT;}
            case "<<",">>"->{imm(2,op.equals("<<")?0:1);call("num_shift");return Ty.INT;}
            case "<",">","<=",">="->{
                int cond=switch(op){case "<"->LT;case ">"->GT;case "<="->LE;default->GE;};
                if(optLevel>=2&&optStep()){
                    String slow=fresh("boxed_compare"),done=fresh("compared");
                    andReg(3,0,1);testLowBit(3);bc(EQ,slow);
                    cmp(1,0);branch(done);
                    label(slow);call("num_compare");zeroCmp(0);label(done);
                }else{call("num_compare");zeroCmp(0);}
                cset(0,cond);return Ty.BOOL;
            }
            default->throw error(n,"unsupported runtime operator: "+op);
        }
    }
    Ty ioCallType(String name,List<Ty> args,Node n){
        if(args.size()!=LibSignatures.IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        if(name.equals("io.read")){checkKnown(args.get(0),Ty.INT,n);return Ty.ARRAY;}
        if(name.equals("io.write")){Ty t=args.get(0);if(t!=Ty.UNKNOWN&&t!=Ty.STRING&&t!=Ty.ARRAY)throw error(n,"io.write requires string or numeric byte array");return Ty.VOID;}
        return Ty.STRING;
    }
    Ty ioCall(Node n,String name){
        int count=n.children().size()-1;if(count!=LibSignatures.IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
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
        if(args.size()!=LibSignatures.TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        switch(name){
            case "string.decode"->checkKnown(args.get(0),Ty.ARRAY,n);
            case "string.join"->{checkKnown(args.get(0),arrayOf(Ty.STRING,n),n);checkKnown(args.get(1),Ty.STRING,n);}
            default->{for(Ty t:args)checkKnown(t,Ty.STRING,n);}
        }
        return name.equals("string.split")?arrayOf(Ty.STRING,n):name.equals("string.encode")?Ty.ARRAY:Ty.STRING;
    }
    Ty textCall(Node n,String name){
        int count=n.children().size()-1;if(count!=LibSignatures.TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        List<Ty> args=new ArrayList<>();for(int i=1;i<=count;i++){Ty t=expr(n.children().get(i));requireValue(t,n);args.add(t);push(0);}
        Ty result=textCallType(name,args,n);for(int i=count-1;i>=0;i--)pop(i);
        if(name.equals("string.upper")||name.equals("string.lower")){needsCaseTables=true;imm(1,name.equals("string.upper")?0:1);call("string_case");}
        else call(name.replace('.','_'));
        return result;
    }
    Ty arrayCallType(String name,List<Ty> args,Node n){
        if(args.size()!=LibSignatures.ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        Ty t=args.get(0);
        if(t==Ty.UNKNOWN)return Ty.UNKNOWN;
        if(t.element==null)throw error(n,"expected ARRAY, found "+t);
        Ty e=t.element;
        switch(name){
            case "array.append"->checkKnown(args.get(1),e,n);
            case "array.insert"->{checkKnown(args.get(1),Ty.INT,n);checkKnown(args.get(2),e,n);}
            case "array.remove"->checkKnown(args.get(1),Ty.INT,n);
            case "array.slice"->{checkKnown(args.get(1),Ty.INT,n);checkKnown(args.get(2),Ty.INT,n);}
            case "array.concat"->checkKnown(args.get(1),t,n);
            case "array.sort"->require(t,Ty.ARRAY,n);
        }
        return t;
    }
    Ty arrayCall(Node n,String name){
        int count=n.children().size()-1;if(count!=LibSignatures.ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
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
            case "array.slice"->call("array_slice");
            case "array.concat"->{mov(2,0);mov(0,1);mov(1,2);call("array_concat");}
            case "array.reverse"->call("array_reverse");
            case "array.sort"->call("array_sort");
        }return ret;
    }
    Ty coreType(String name,List<Ty> args,Node n){
        if(name.startsWith("intrinsic.")&&!"<math>".equals(n.at().source()))throw error(n,"internal numeric primitive");
        if(args.size()!=LibSignatures.CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
        for(Ty t:args)if(t==Ty.VOID)throw error(n,"void argument to "+name);
        Ty t=args.get(0);
        switch(name){
            case "type":return Ty.STRING;
            case "is":checkKnown(args.get(1),Ty.STRING,n);return Ty.BOOL;
            case "assert":checkKnown(t,Ty.BOOL,n);return Ty.VOID;
            case "boolean":if(t!=Ty.UNKNOWN&&t!=Ty.INT&&t!=Ty.BOOL&&t!=Ty.STRING)throw error(n,"boolean requires number, boolean or string");return Ty.BOOL;
            case "number":if(t!=Ty.UNKNOWN&&t!=Ty.INT&&t!=Ty.BOOL&&t!=Ty.STRING)throw error(n,"number requires number, boolean or string");return Ty.INT;
            default:for(Ty x:args)checkKnown(x,Ty.INT,n);return Ty.INT;
        }
    }
    void coreTypeName(Ty t,Node n){
        if(t.klass!=null){dispatchType(t.klass,n);return;}
        stringLiteral(declaredTypeName(t),n);
    }
    String declaredTypeName(Ty t){
        if(t.klass!=null)return t.klass.name;
        return t==Ty.INT?"number":t==Ty.BOOL?"boolean":t==Ty.STRING?"string":t.element!=null?"array":t.mapValue!=null?"map":t.functionKey!=null?"function":t.label;
    }
    Ty coreCall(Node n,String name){
        if(n.children().size()-1!=LibSignatures.CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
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
            case "intrinsic.numerator"->call("rat_split");
            case "intrinsic.denominator"->{call("rat_split");mov(0,1);}
            case "intrinsic.quotient"->{
                call("rat_split");mov(2,0);mov(0,1);mov(1,2);call("math_quotient");
            }
            case "intrinsic.isqrt"->call("math_isqrt_exact");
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
        if((count&1)!=0)st(31,31,bytes-8);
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
            Ty result=bindType(args,n);imm(0,count-1);call("alloc_closure");
            for(int i=count-1;i>0;i--){pop(9);st(9,0,i*8);}
            return result;
        }
        if(LibSignatures.IO_BUILTINS.containsKey(name))return ioCall(n,name);
        if(LibSignatures.TEXT_BUILTINS.containsKey(name))return textCall(n,name);
        if(LibSignatures.ARRAY_BUILTINS.containsKey(name))return arrayCall(n,name);
        if(LibSignatures.CORE_BUILTINS.containsKey(name))return coreCall(n,name);
        if(name.startsWith("native.")){
            nativeArity(name,count,n);
            boolean signed=nativeObject.exports.get(name).signed();
            for(int i=1;i<=count;i++){
                require(expr(n.children().get(i)),Ty.INT,n);call(signed?"cap_i64":"cap_u64");push(0);
            }
            int cleanup=prepareCall(count);call(name);finishCall(cleanup);
            call(signed?"num_encode":"cap_uencode");return Ty.INT;
        }
        if(LibSignatures.CAP_BUILTINS.contains(name))return capCall(n,name);
        if(LibSignatures.STRING_BUILTINS.containsKey(name)){
            if(count!=LibSignatures.STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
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
        if(LibSignatures.MAP_BUILTINS.containsKey(name)){
            if(count!=LibSignatures.MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);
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
        // The generic source remains the implementation at O0/O1. Only the
        // resolved library definition may use the contiguous ARM64 scan.
        if(optLevel>=2&&count==2&&Modules.isArraySearch(name+"/2")){
            pop(1);pop(0);
            Ty e=args.getFirst().element;
            String scan=arrayFindLabels.computeIfAbsent(e,k->fresh("array_find"));
            if(e==Ty.STRING||childType(e)!=null)equalLabel(e);
            call(scan);
            if(name.endsWith("array.contains")){imm(1,-1);cmp(0,1);cset(0,NE);return Ty.BOOL;}
            return Ty.INT;
        }
        Unit u=units.get(new Signature(name+"/"+count,args));
        if(u==null||u.result==Ty.UNKNOWN)throw error(n,"unresolved specialization: "+name+args);
        int cleanup=prepareCall(count);call(u.label);finishCall(cleanup);
        return u.result;
    }
    void schedule(Unit u){if(queued.add(u))pending.addLast(u);}
    final Map<String,Integer> signatureCounts=new HashMap<>();
    Unit specialize(String key,List<Ty> args,Node site){
        Signature sig=new Signature(key,args);Unit old=units.get(sig);if(old!=null)return old;
        if(units.size()>=4096||signatureCounts.merge(key,1,Integer::sum)>512)
            throw error(site,"specialization budget exceeded (512 per overload, 4096 total)");
        Function f=functions.get(key);if(f==null)throw error(site,"unresolved runtime function: "+key);
        if ("<math>".equals(f.node.at().source()) && key.endsWith("math.sum/1")) checkKnown(args.getFirst(),Ty.ARRAY,site);
        if(Modules.isArraySearch(key)&&args.getFirst()!=Ty.UNKNOWN){
            Ty array=args.getFirst();
            if(array.element==null)throw error(site,"expected ARRAY, found "+array);
            checkKnown(args.get(1),array.element,site);
        }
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
                case "member","supermember"->{Ty t=expression(n.children().get(0));yield t==Ty.UNKNOWN?Ty.UNKNOWN:restrict(field(fieldClass(n,klass(t,n),caller()),n.value(),caller(),n).type,accessOf(t),n);}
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
            if(reflection(k,n))return reflectionType(n,args);
            if(Set.of("readOnly","writable").contains(n.value()))return view(recv,n);
            if(n.value().equals("destroy")&&accessOf(recv)!=Access.OWNER)throw error(n,"owner required for destroy");
            if(Set.of("destroy","exists","type").contains(n.value())){
                if(count!=0)throw error(n,"object lifecycle method takes no arguments");
                return switch(n.value()){case "destroy"->Ty.VOID;case "exists"->Ty.BOOL;default->Ty.STRING;};
            }
            if(n.value().equals("init"))throw error(n,"constructor can only be invoked by new");
            Method m=method(k,n.value(),count,caller(),n);checkAccess(recv,m,n);Ty result=useMethod(m,args,n);
            if(m.exported)for(Klass c:descendants(k)){
                Ty r=useMethod(method(c,n.value(),count,caller(),n),args,n);
                if(r!=Ty.UNKNOWN&&result!=Ty.UNKNOWN&&!assignable(r,result))throw error(n,"incompatible override return type");
            }
            return restrict(result,accessOf(recv),n);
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
            if(LibSignatures.STRING_BUILTINS.containsKey(name)){if(count!=LibSignatures.STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);return name.equals("string.contains")?Ty.BOOL:Set.of("string.length","string.codePointAt","string.indexOf").contains(name)?Ty.INT:Ty.STRING;}
            if(name.equals("array.fill")){if(count!=2)throw error(n,"array.fill requires length and value");return arrayOf(args.get(1),n);}
            if(LibSignatures.MAP_BUILTINS.containsKey(name)){if(count!=LibSignatures.MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);return mapCallType(name,args,n);}
            if(LibSignatures.IO_BUILTINS.containsKey(name))return ioCallType(name,args,n);
            if(LibSignatures.TEXT_BUILTINS.containsKey(name))return textCallType(name,args,n);
            if(LibSignatures.ARRAY_BUILTINS.containsKey(name)){
                if(callbackBuiltin(name)){if(count!=2)throw error(n,"wrong argument count for "+name);Ty source=args.get(0),fn=args.get(1);if(source==Ty.UNKNOWN||fn==Ty.UNKNOWN)return Ty.UNKNOWN;if(source.element==null)throw error(n,"expected ARRAY for "+name);return callbackResult(name,source,inferCall(fn,List.of(source.element),n),n);}
                return arrayCallType(name,args,n);
            }
            if(LibSignatures.CORE_BUILTINS.containsKey(name))return coreType(name,args,n);
            if(name.startsWith("native.")){
                nativeArity(name,count,n);
                for(Ty t:args)checkKnown(t,Ty.INT,n);
                return Ty.INT;
            }
            if(LibSignatures.CAP_BUILTINS.contains(name))return capCallType(n,name,args);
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
            else if(LibSignatures.STRING_BUILTINS.containsKey(name)){if(count!=LibSignatures.STRING_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(LibSignatures.MAP_BUILTINS.containsKey(name)){if(count!=LibSignatures.MAP_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(LibSignatures.IO_BUILTINS.containsKey(name)){if(count!=LibSignatures.IO_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(LibSignatures.TEXT_BUILTINS.containsKey(name)){if(count!=LibSignatures.TEXT_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(LibSignatures.ARRAY_BUILTINS.containsKey(name)){if(count!=LibSignatures.ARRAY_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(LibSignatures.CORE_BUILTINS.containsKey(name)){if(count!=LibSignatures.CORE_BUILTINS.get(name))throw error(n,"wrong argument count for "+name);}
            else if(name.startsWith("native."))nativeArity(name,count,n);
            else if(LibSignatures.CAP_BUILTINS.contains(name)){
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
    void objectRuntime(){LibObjects.objectRuntime(this);}
    void callStatement(Node n){String name=a.path(n.children().get(0));if(name.equals("io.print")||name.equals("io.println")){if(n.children().size()!=2)throw error(n,"expected one argument");print(n.children().get(1));if(name.equals("io.println"))text("\r\n");return;}if(name.equals("hardware.halt")){if(n.children().size()!=1)throw error(n,"halt takes no arguments");branch("halt");return;}expr(n);}
    // A literal suffix cannot call user code or publish the left operand.
    // Commit only if the entire private tail fits. Otherwise use ordinary COW.
    boolean appendLiteral(Node stmt,Node lhs,Node rhs){
        String name=lhs.value();
        Integer flag=uniqueSlots.get(name);
        if(flag==null||types.get(name)!=Ty.STRING||!assigned.contains(name)||!optStep())return false;
        Node suffix=rhs;
        if(stmt.value().equals("=")){
            if(!rhs.tag().equals("binary")||!rhs.value().equals("+"))return false;
            Node left=rhs.children().getFirst();
            if(!left.tag().equals("name")||!left.value().equals(name))return false;
            suffix=rhs.children().getLast();
        }else if(!stmt.value().equals("+="))return false;
        if(!suffix.tag().equals("string")||suffix.value().length()>32)return false;
        int[] cps=suffix.value().codePoints().toArray();
        int bytes=cps.length*8;
        String copy=fresh("append_copy"),done=fresh("append_done");
        borrow(name,lhs);
        ld(3,29,flag);zeroCmp(3);bc(EQ,copy);
        ld(4,0,0);imm(5,8);madd(6,4,5,0);addi(6,6,8);
        cmp(6,28);bc(NE,copy);
        if(elasticHeap){imm(7,bitmapEnd);ld(7,7,8);subi(7,7,bytes);}
        else imm(7,heapEnd-bytes);
        cmp(28,7);bc(HI,copy);
        for(int i=0;i<cps.length;i++){imm(3,cps[i]);st(3,28,i*8);}
        addi(28,28,bytes);addi(4,4,cps.length);st(4,0,0);
        subi(6,0,16);sub(7,28,6);st(7,6,0);branch(done);
        label(copy);push(0);stringLiteral(suffix.value(),suffix);pop(1);call("string_concat");
        label(done);bind(name,Ty.STRING,lhs);st(0,29,flag);
        return true;
    }
    void statement(Node n){switch(n.tag()){
        case "program","block"->{for(Node x:n.children())statement(x);}
        case "assign"->{Node l=n.children().get(0),r=n.children().get(1);if(l.tag().equals("index")){indexAssign(n,l,r);break;}if(l.tag().equals("member")||l.tag().equals("supermember")){fieldAssign(n,l,r);break;}if(!l.tag().equals("name"))throw error(l,"assignment requires a local variable or array element");if(appendLiteral(n,l,r))break;Ty t;if(n.value().equals("="))t=expr(r);else{Ty old=load(l.value(),l);push(0);Ty next=expr(r);pop(1);t=bop(n.value().substring(0,1),old,next,n);}bind(l.value(),t,l);
            if(uniqueSlots.containsKey(l.value())&&n.value().equals("=")&&
               (r.tag().equals("string")||r.tag().equals("array")||r.tag().equals("map")||
                r.tag().equals("call")&&"array.fill".equals(a.path(r.children().getFirst()))))
                st(0,29,uniqueSlots.get(l.value()));}
        case "expression"->{Node x=n.children().get(0);if(x.tag().equals("call"))callStatement(x);
            else if(optLevel>=1&&x.tag().equals("postfix")&&x.children().getFirst().tag().equals("name"))
                unary(new Node("unary",x.value(),x.at(),x.children()));
            else expr(x);}
        case "if"->{String no=fresh("else"),end=fresh("ifend");loopTest(n.children().get(0),no);Set<String> before=new LinkedHashSet<>(assigned);statement(n.children().get(1));Set<String> yes=new LinkedHashSet<>(assigned);branch(end);label(no);assigned=new LinkedHashSet<>(before);if(n.children().size()>2)statement(n.children().get(2));assigned.retainAll(yes);label(end);}
        case "while"->{
            String start=fresh("while"),exit=fresh("exit");
            Set<String> before=new LinkedHashSet<>(assigned);
            if(optLevel>=2){
                int pos=a.code.size();
                if(dynamicSums.containsKey(n))dynamicSums.get(n).emit(this,exit);
                if(a.code.size()==pos&&neon)new NeonLoop(this).attempt(n,exit);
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
        parameters=new HashSet<>();for(Node p:f.params)parameters.add(p.value());
        registers=optLevel>=2?new HotLocal(this).pick(body,f.params,u.args):Map.of();
        for(int reg:new LinkedHashSet<>(registers.values()))if(reg>=19){st(reg,29,frameBytes);frameBytes+=8;}
        savedEnd=frameBytes;
        for(int reg:new LinkedHashSet<>(registers.values()))if(Collections.frequency(registers.values(),reg)>1){
            sharedHomes.put(reg,frameBytes);frameBytes+=8;
        }
        for(int i=0;i<f.params.size();i++){Node p=f.params.get(i);types.put(p.value(),u.args.get(i));assigned.add(p.value());if(i>=8){incoming.put(a.code.size(),i-8);ld(9,29,0);}st(i<8?i:9,29,slot(p.value(),p));initOwnership(p.value(),u.args.get(i),p);mirror(p.value(),i<8?i:9);}
        statement(body);if(u.result!=Ty.VOID)branch("trap");label(ret);
        for(int reg:new LinkedHashSet<>(registers.values()))if(reg>=19)ld(reg,29,(reg-18)*8);
        epilogue();registers=Map.of();sharedHomes.clear();
    }

    // Encoding is confined to the target adapter. Library code names operations.
    void ret(){emit(0xd65f03c0);}
    void svc(int id){emit(0xd4000001|(id<<5));}
    void wfe(){emit(0xd503205f);}
    void dmbSystem(){emit(0xd5033fbf);}
    void isb(){emit(0xd5033fdf);}
    void readFrequency(){emit(0xd53be000);}
    void readVirtualCounter(){emit(0xd53be040);}
    void pollSet(int reg,int bit){emit(0x37000000|(bit<<19)|(0x3fff<<5)|reg);}
    void smulh(int d,int n,int m){emit(0x9b407c00|(m<<16)|(n<<5)|d);}
    void sdiv(int d,int n,int m){emit(0x9ac00c00|(m<<16)|(n<<5)|d);}
    void signMask(int d,int n){emit(0x937ffc00|(n<<5)|d);}
    void testLowBit(int n){emit(0xf240001f|(n<<5));}
    void adds(int d,int n,int m){emit(0xab000000|(m<<16)|(n<<5)|d);}
    void subs(int d,int n,int m){emit(0xeb000000|(m<<16)|(n<<5)|d);}
    void asr1(int d,int n){emit(0x9341fc00|(n<<5)|d);}
    void asrv(int d,int n,int m){emit(0x9ac02800|(m<<16)|(n<<5)|d);}
    void xorReg(int d,int n,int m){emit(0xca000000|(m<<16)|(n<<5)|d);}
    void loadByte(int d,int n){emit(0x39400000|(n<<5)|d);}
    void storeByte(int d,int n){emit(0x39000000|(n<<5)|d);}
    void bitmapAddress(){LibHeap.bitmapAddress(this);}
    void heapRuntime(){LibHeap.heapRuntime(this);}
    void arrayRuntime(){LibCollections.arrayRuntime(this);}
    Ty childType(Ty t){return LibCollections.childType(this,t);}
    void typedArrayRuntime(){LibCollections.typedArrayRuntime(this);}
    void mapRuntime(){LibCollections.mapRuntime(this);}
    void typedMapRuntime(){LibCollections.typedMapRuntime(this);}
    void scalarByte(int shift,int prefix,boolean continuation){LibStrings.scalarByte(this,shift,prefix,continuation);}
    void stringRuntime(){LibStrings.stringRuntime(this);}
    void compactPair(String slow){LibNumbers.compactPair(this,slow);}
    void smallAdd(){LibNumbers.smallAdd(this);}
    void smallMultiply(){LibNumbers.smallMultiply(this);}
    void smallRem(){LibNumbers.smallRem(this);}
    void numberRuntime(){LibNumbers.numberRuntime(this);}
    void saveBig(){LibNumbers.saveBig(this);}
    void restoreBig(){LibNumbers.restoreBig(this);}
    void bigAddRuntime(){LibNumbers.bigAddRuntime(this);}
    void bigMultiplyRuntime(){LibNumbers.bigMultiplyRuntime(this);}
    void bigStringRuntime(){LibNumbers.bigStringRuntime(this);}
    void bigDivisionRuntime(){LibNumbers.bigDivisionRuntime(this);}
    void bigPowerRuntime(){LibNumbers.bigPowerRuntime(this);}
    void ifRat(int r,String dest){LibNumbers.ifRat(this,r,dest);}
    void rationalRuntime(){LibNumbers.rationalRuntime(this);}
    void bitwiseRuntime(){LibNumbers.bitwiseRuntime(this);}
    void shiftRuntime(){LibNumbers.shiftRuntime(this);}
    void memoryRuntime(){LibDevices.memoryRuntime(this);}
    void hardwareRuntime(){LibDevices.hardwareRuntime(this);}
    void coreRuntime(){LibCore.coreRuntime(this);}
    void arrayLibraryRuntime(){LibCore.arrayLibraryRuntime(this);}
    void unicodeCaseTree(List<int[]> entries,int lo,int hi){LibText.unicodeCaseTree(this,entries,lo,hi);}
    void utfByteStore(int reg,int array,int offset){LibText.utfByteStore(this,reg,array,offset);}
    void textLibraryRuntime(){LibText.textLibraryRuntime(this);}
    void ioRuntime(){LibConsole.ioRuntime(this);}
    void runtime(){LibConsole.runtime(this);}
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
        // QEMU virt VirtIO transports. Device, EL1 only, execute never.
        if(nativeObject!=null&&nativeObject.exports.containsKey("native.diskInit")&&!nativeObject.exports.containsKey("native.boardInit"))
            tableEntry(PT_LOW,80,0x0a000000L|nx|0x401);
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
        LlvmPass llvm=new LlvmPass(this);optimized=llvm.optimize(optimized);
        if(optimized==program&&llvm.dynamic.isEmpty())return checked;
        RuntimeArm64 next=new RuntimeArm64(heapEnd-HEAP_START,hardware,2,optBudget,user,worker,kernelHeap);next.tasks=tasks;
        next.dynamicSums=llvm.dynamic;next.neon=neon;next.nativeObject=nativeObject;next.mmuEnabled=mmuEnabled;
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
        imm(16,HANDLER);mov(31,16);st(31,31,32);st(31,31,40);st(31,31,0);st(31,31,8);st(31,31,16);st(31,31,24);imm(28,HEAP_START);imm(3,bitmapEnd);st(31,3,0);
        if(elasticHeap){imm(4,kernelHeap?HEAP_START:HEAP_START+(1<<21));st(4,3,8);}
        // Immutable emergency exception string outside the heap. It must be
        // available even when the physical allocator cannot commit one page.
        if(kernelHeap){
            String message="kernel heap exhausted";
            imm(4,message.length());st(4,3,16);
            for(int i=0;i<message.length();i++){imm(4,message.charAt(i));st(4,3,24+i*8);}
        }
        if(!user&&!worker)VirtBoard.console(a);
        if(timer()&&!mmuEnabled)throw error(program,"timer requires --mmu on");
        if(mmuEnabled){call("mmu_enable");if(neon)new NeonLoop(this).enable();mmuProbe();if(timer())call("irq_init");}
        reset(null);prologue();for(Node raw:program.children()){Node n=raw.tag().equals("visibility")?raw.children().get(0):raw;if(!Set.of("func","const","class").contains(n.tag()))statement(n);}finishFrame();branch("halt");for(Unit u:units.values())function(u);runtime();if(nativeObject!=null)nativeObject.emit(this);resolve();if(a.code.size()*4L>0x800000)throw new IllegalStateException("program overlaps reserved stack");ByteBuffer b=ByteBuffer.allocate(a.code.size()*4).order(ByteOrder.LITTLE_ENDIAN);a.code.forEach(b::putInt);return b.array();
    }
}
