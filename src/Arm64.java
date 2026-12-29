import java.nio.file.*;
import java.nio.*;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** P2 bootstrap, restricted freestanding backend. All encodings are project-owned. */
final class Arm64 {
    static final long LOAD = VirtBoard.LOAD;
    static final long UART = VirtBoard.UART;
    final ArrayList<Integer> code = new ArrayList<>();
    final Map<String,Object> constants = new LinkedHashMap<>();
    boolean halted;
    void emit(int instruction){code.add(instruction);}
    // ADD Xd, Xbase, Xindex, LSL #3 for 8-byte slots. SP is not valid here.
    void slotAddress(int dst,int base,int index){
        if(base<0||base>=31||index<0||index>=31||dst<0||dst>=31)
            throw new IllegalArgumentException("slot address requires general registers");
        emit(0x8b000c00|(index<<16)|(base<<5)|dst);
    }
    void saveFramePair(){emit(0xa9007bfd);} // STP X29,X30,[SP]
    void restoreFramePair(){emit(0xa8c17bfd);} // LDP X29,X30,[SP],#16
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
            String v=n.value();
            if(v.startsWith("0x")||v.startsWith("0X"))return bounded(new BigInteger(v.substring(2),16),n);
            if(v.indexOf('/')>=0){String[] p=v.split("/",-1);return exact(new BigInteger(p[0]),new BigInteger(p[1]),n);}
            if(v.indexOf('.')<0&&v.indexOf('e')<0&&v.indexOf('E')<0)return bounded(new BigInteger(v),n);
            BigDecimal d=new BigDecimal(v);long scale=d.scale();
            if(Math.abs(scale)>300000||d.unscaledValue().bitLength()>1000000)throw unsupported(n,"decimal literal exceeds compile-time size budget");
            BigInteger unscaled=d.unscaledValue();
            return scale>=0?exact(unscaled,BigInteger.TEN.pow((int)scale),n):bounded(unscaled.multiply(BigInteger.TEN.pow((int)-scale)),n);
        }catch(NumberFormatException e){throw unsupported(n,"invalid exact numeric literal");}
    }
    Object negate(Object v,Node n){Fraction x=parts(v,n);return exact(x.numerator().negate(),x.denominator(),n);}
    Object evaluate(Node n){
        return switch(n.tag()){
            case "number" -> parseNumber(n);
            case "string" -> n.value();
            case "boolean" -> Boolean.valueOf(n.value());
            case "name" -> {if(!constants.containsKey(n.value()))throw unsupported(n,"unknown compile-time constant: "+n.value());yield constants.get(n.value());}
            case "unary" -> {Object a=evaluate(n.children().get(0));yield switch(n.value()){case "+"->{parts(a,n);yield a;}case "-"->negate(a,n);case "~"->bounded(integer(a,n).not(),n);case "!","not"->!bool(a,n);default->throw unsupported(n,"unsupported unary operation: "+n.value());};}
            case "binary" -> {
                Object a=evaluate(n.children().get(0));
                if(n.value().equals("and")&&!bool(a,n))yield false;
                if(n.value().equals("or")&&bool(a,n))yield true;
                Object b=evaluate(n.children().get(1));
                if(n.value().equals("+")&&(a instanceof String||b instanceof String))yield a.toString()+b.toString();
                if(n.value().equals("==")||n.value().equals("!=")){if(a.getClass()!=b.getClass()&&!(numeric(a)&&numeric(b)))throw unsupported(n,"equality requires matching types");yield n.value().equals("==")==a.equals(b);}
                if(n.value().equals("and")||n.value().equals("or"))yield bool(b,n);
                Fraction x=parts(a,n),y=parts(b,n);
                BigInteger p=x.numerator(),q=x.denominator(),r=y.numerator(),t=y.denominator();
                yield switch(n.value()){
                    case "+"->exact(p.multiply(t).add(r.multiply(q)),q.multiply(t),n);
                    case "-"->exact(p.multiply(t).subtract(r.multiply(q)),q.multiply(t),n);
                    case "*"->exact(p.multiply(r),q.multiply(t),n);
                    case "/"->exact(p.multiply(t),q.multiply(r),n);
                    case "&"->bounded(integer(a,n).and(integer(b,n)),n);case "|"->bounded(integer(a,n).or(integer(b,n)),n);case "^"->bounded(integer(a,n).xor(integer(b,n)),n);
                    case "<<",">>"->{BigInteger v=integer(a,n),k=integer(b,n);if(k.signum()<0)throw unsupported(n,"negative shift");if(k.compareTo(BigInteger.valueOf(1000000))>0){if(n.value().equals(">>"))yield v.signum()<0?BigInteger.valueOf(-1):BigInteger.ZERO;if(v.signum()==0)yield BigInteger.ZERO;throw unsupported(n,"compile-time shift size budget exceeded");}int count=k.intValueExact();if(n.value().equals("<<")&&(long)v.bitLength()+count>1000000)throw unsupported(n,"compile-time shift size budget exceeded");yield bounded(n.value().equals("<<")?v.shiftLeft(count):v.shiftRight(count),n);}
                    case "%"->{BigInteger m=integer(a,n),k=integer(b,n);if(k.signum()==0)throw unsupported(n,"division by zero");if(m.signum()<0||k.signum()<0)throw unsupported(n,"negative remainder semantics pending");yield m.remainder(k);}
                    case "**"->{BigInteger exp=integer(b,n);if(exp.abs().compareTo(BigInteger.valueOf(4096))>0)throw unsupported(n,"compile-time power budget exceeded");int k=exp.abs().intValueExact();if((long)Math.max(p.bitLength(),q.bitLength())*k>1000000)throw unsupported(n,"compile-time power size budget exceeded");yield exp.signum()<0?exact(q.pow(k),p.pow(k),n):exact(p.pow(k),q.pow(k),n);}
                    case "<"->p.multiply(t).compareTo(r.multiply(q))<0;case ">"->p.multiply(t).compareTo(r.multiply(q))>0;case "<="->p.multiply(t).compareTo(r.multiply(q))<=0;case ">="->p.multiply(t).compareTo(r.multiply(q))>=0;
                    default->throw unsupported(n,"unsupported binary operator: "+n.value());
                };
            }
            default -> throw unsupported(n,"expression is not supported by P2: "+n.tag());
        };
    }
    BigInteger integer(Object o,Node n){if(!(o instanceof BigInteger x))throw unsupported(n,"expected integer");return x;}
    boolean bool(Object o,Node n){if(!(o instanceof Boolean x))throw unsupported(n,"expected boolean");return x;}
    BigInteger bounded(BigInteger x,Node n){if(x.bitLength()>1_000_000)throw unsupported(n,"compile-time value size budget exceeded");return x;}
    Diagnostic unsupported(Node n,String s){return new Diagnostic(n.at(),s);}
    String path(Node n){if(n.tag().equals("name"))return n.value();if(n.tag().equals("member"))return path(n.children().get(0))+"."+n.value();throw unsupported(n,"unsupported call target");}
    void statement(Node n){
        if(halted)throw unsupported(n,"statement after halt");
        if(n.tag().equals("program")||n.tag().equals("block")){for(Node st:n.children())statement(st);return;}
        if(n.tag().equals("const")){if(constants.containsKey(n.value()))throw unsupported(n,"duplicate constant");constants.put(n.value(),evaluate(n.children().get(0)));return;}
        if(n.tag().equals("if")){boolean c=bool(evaluate(n.children().get(0)),n);if(c||n.children().size()>2)statement(n.children().get(c?1:2));return;}
        if(!n.tag().equals("expression")||!n.children().get(0).tag().equals("call"))throw unsupported(n,"P2 native backend supports const, compile-time if, io.print/println and hardware.halt only; parsed but not compiled: "+n.tag());
        Node call=n.children().get(0);String name=path(call.children().get(0));
        switch(name){
            case "io.print","io.println"->{if(call.children().size()!=2)throw unsupported(call,"expected one print argument");print(evaluate(call.children().get(1)).toString());if(name.equals("io.println"))print("\r\n");}
            case "hardware.halt"->{if(call.children().size()!=1)throw unsupported(call,"halt takes no arguments");halt();}
            default->throw unsupported(call,"unsupported freestanding call: "+name);
        }
    }
    byte[] image(Node program){
        // Configure the QEMU virt PL011 at its known platform MMIO address.
        VirtBoard.console(this);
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
        byte[] payload=new Arm64().image(Virelc.parse("const n=2**3\nif (n==8) { io.println(\"Hello\") }"));ByteBuffer b=ByteBuffer.wrap(elf(payload)).order(ByteOrder.LITTLE_ENDIAN);
        Virelc.eq(b.getInt(0),0x464c457f);Virelc.eq((int)b.getShort(18),183);Virelc.eq(b.getLong(24),LOAD);Virelc.eq(b.getLong(96),(long)payload.length);Virelc.eq(ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).getInt(payload.length-4),0x17ffffff);
        for(String bad:List.of("x=1","while true { io.println(1) }","io.println(unknown)","io.println(1/0)")){try{new Arm64().image(Virelc.parse(bad));throw new AssertionError("accepted unsupported program: "+bad);}catch(Diagnostic ok){}}
        new Arm64().image(Virelc.parse("io.println(1/2); io.println(0.1+0.2==0.3)"));
        System.out.println("P2: ELF structural and explicit rejection tests passed (not an emulator execution)");
    }
}
