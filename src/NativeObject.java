import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Explicitly trusted, self-contained AArch64 ELF object. Never run in the host process. */
final class NativeObject {
    record Entry(int arity,int offset){}
    final Map<String,Entry> exports=new LinkedHashMap<>();
    private final byte[] code;
    private final int alignment;
    private static final Pattern SYMBOL=Pattern.compile("virel_u64_([0-9]{1,2})_([A-Za-z_][A-Za-z_0-9]*)");
    private static void check(boolean condition,String message){
        if(!condition)throw new Diagnostic(1,1,"native object: "+message);
    }
    private record Section(int kind,long flags,int start,int length,int link,int info,int align,int stride){}
    private static int bounded(long n){
        check(n>=0&&n<=8*1024*1024,"invalid offset or size");return (int)n;
    }
    NativeObject(Path path)throws IOException{
        byte[] data;
        try(var in=Files.newInputStream(path)){data=in.readNBytes(8*1024*1024+1);}
        check(data.length>=64&&data.length<=8*1024*1024,"size");
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        check(b.getInt(0)==0x464c457f&&data[4]==2&&data[5]==1&&data[6]==1
               && b.getShort(16)==1&&b.getShort(18)==183&&b.getInt(20)==1,"expected AArch64 ELF64 LE ET_REL");
        int table=bounded(b.getLong(40)),count=Short.toUnsignedInt(b.getShort(60));
        check(b.getShort(58)==64&&count>0&&table+64L*count<=data.length,"section table");
        Section[] sections=new Section[count];
        int text=-1,sym=-1;
        for(int i=0;i<count;i++){
            int p=table+i*64;
            Section s=new Section(b.getInt(p+4),b.getLong(p+8),bounded(b.getLong(p+24)),
                    bounded(b.getLong(p+32)),b.getInt(p+40),b.getInt(p+44),
                    bounded(b.getLong(p+48)),bounded(b.getLong(p+56)));
            sections[i]=s;
            check(s.start+s.length<=data.length,"section range");
            if(s.length==0)continue;
            if(s.kind==2){check(sym<0,"multiple symbol tables");sym=i;}
            if((s.flags&2)!=0){
                check(text<0&&s.kind==1&&s.flags==6&&s.length%4==0,"only one RX section permitted");
                text=i;
            }
        }
        check(text>0&&sym>0,"missing code or symbols");
        for(Section s:sections)check(!((s.kind==4||s.kind==9)&&s.info==text&&s.length>0),"unresolved code relocations");
        Section t=sections[text],syms=sections[sym];
        check(syms.stride==24&&syms.length%24==0&&syms.link>0&&syms.link<count,"symbol table");
        Section strings=sections[syms.link];check(strings.kind==3,"symbol names");
        alignment=Math.max(4,t.align);
        check(alignment<=4096&&Integer.bitCount(alignment)==1,"code alignment");
        code=Arrays.copyOfRange(data,t.start,t.start+t.length);
        for(int i=0;i<syms.length;i+=24){
            int p=syms.start+i;
            if(data[p+4]!=0x12 || Short.toUnsignedInt(b.getShort(p+6))!=text)continue;
            int start=bounded(b.getInt(p));
            check(start<strings.length,"name offset");
            int end=start;
            while(end<strings.length&&data[strings.start+end]!=0&&end-start<256)end++;
            check(end<strings.length&&end-start<256,"bad symbol name");
            var m=SYMBOL.matcher(new String(data,strings.start+start,end-start,StandardCharsets.US_ASCII));
            if(!m.matches())continue;
            int offset=bounded(b.getLong(p+8)),length=bounded(b.getLong(p+16)),arity=Integer.parseInt(m.group(1));
            check(offset%4==0&&length>0&&offset+length<=code.length&&arity<=64,"function extent or arity");
            check(exports.putIfAbsent("native."+m.group(2),new Entry(arity,offset))==null,"duplicate native binding");
        }
        check(!exports.isEmpty(),"no virel_u64_N_name functions");
    }
    void emit(RuntimeArm64 a){
        while(a.a.code.size()*4%alignment!=0)a.emit(0xd503201f);
        int base=a.a.code.size();
        exports.forEach((key,value)->a.labels.put(key,base+value.offset/4));
        ByteBuffer buf=ByteBuffer.wrap(code).order(ByteOrder.LITTLE_ENDIAN);
        while(buf.hasRemaining())a.emit(buf.getInt());
    }
}
